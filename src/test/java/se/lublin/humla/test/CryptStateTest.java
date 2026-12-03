package se.lublin.humla.test;

import junit.framework.TestCase;

import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import se.lublin.humla.net.CryptState;

/**
 * Unit tests for {@link CryptState} OCB-AES128 encryption, decryption,
 * out-of-order replay detection, unsigned-byte loss accounting, resync, and TX/RX concurrency.
 */
public class CryptStateTest extends TestCase {

    private static byte[] makeBytes(int len, int seed) {
        byte[] b = new byte[len];
        new Random(seed).nextBytes(b);
        return b;
    }

    private static void initPair(CryptState client, CryptState server, byte[] key, byte[] clientNonce, byte[] serverNonce) throws Exception {
        client.setKeys(key, clientNonce, serverNonce);
        server.setKeys(key, serverNonce, clientNonce);
    }

    public void testEncryptDecryptRoundTripVariousLengths() throws Exception {
        CryptState client = new CryptState();
        CryptState server = new CryptState();
        initPair(client, server, makeBytes(16, 1), makeBytes(16, 2), makeBytes(16, 3));

        int[] lengths = {0, 1, 5, 15, 16, 17, 31, 32, 33, 64, 128, 512};
        for (int len : lengths) {
            byte[] plain = makeBytes(len, 100 + len);
            byte[] encrypted = client.encrypt(plain, plain.length);
            assertEquals("Encrypted length must be plain + 4", len + 4, encrypted.length);

            byte[] decrypted = server.decrypt(encrypted, encrypted.length);
            assertNotNull("Decryption failed for length " + len, decrypted);
            assertTrue("Decrypted bytes mismatch for length " + len, Arrays.equals(plain, decrypted));
        }

        assertEquals(lengths.length, server.getGood());
        assertEquals(0, server.getLate());
        assertEquals(0, server.getLost());
        assertEquals(0, server.getRxDecryptErrors());
    }

    /**
     * Regression test for L201 bug: decrypt history check must compare against mDecryptIV[1],
     * NOT mEncryptIV[0]. Previously, when receiver's TX counter mEncryptIV[0] happened to equal
     * the previous history byte (mDecryptIV[1] - 1), valid out-of-order / skipped packets were
     * falsely dropped as replays.
     */
    public void testOutOfOrderNotBlockedByEncryptIVCollision() throws Exception {
        CryptState sender = new CryptState();
        CryptState receiver = new CryptState();

        byte[] key = makeBytes(16, 42);
        byte[] senderIv = new byte[16];
        senderIv[0] = 0x10;
        senderIv[1] = 0x05;

        // Receiver's encrypt IV[0] starts at 0x04 — exactly equal to receiver's seeded history (div[1] - 1 = 0x04)!
        // Under the old L201 bug (comparing history == mEncryptIV[0]), ANY out-of-order packet would fail!
        byte[] receiverEncryptIv = new byte[16];
        receiverEncryptIv[0] = 0x04;

        sender.setKeys(key, senderIv, receiverEncryptIv);
        receiver.setKeys(key, receiverEncryptIv, senderIv);

        byte[] p1 = "packet-1".getBytes();
        byte[] p2 = "packet-2".getBytes();
        byte[] p3 = "packet-3".getBytes();

        byte[] e1 = sender.encrypt(p1, p1.length);
        byte[] e2 = sender.encrypt(p2, p2.length);
        byte[] e3 = sender.encrypt(p3, p3.length);

        // Deliver packet 1 in order
        assertTrue(Arrays.equals(p1, receiver.decrypt(e1, e1.length)));
        // Skip packet 2 and deliver packet 3 (triggers else branch + history check)
        byte[] d3 = receiver.decrypt(e3, e3.length);
        assertNotNull("Skipped-ahead packet must not be falsely rejected by mEncryptIV[0] collision", d3);
        assertTrue(Arrays.equals(p3, d3));
        assertEquals(1, receiver.getLost());

        // Now deliver late packet 2 (out of order)
        byte[] d2 = receiver.decrypt(e2, e2.length);
        assertNotNull("Late out-of-order packet must decrypt cleanly", d2);
        assertTrue(Arrays.equals(p2, d2));
        assertEquals(3, receiver.getGood());
        assertEquals(1, receiver.getLate());
        assertEquals(0, receiver.getLost());

        // Replaying packet 2 MUST be rejected (mDecryptHistory[iv0] == mDecryptIV[1])
        long errorsBefore = receiver.getRxDecryptErrors();
        assertNull("Replayed packet must be rejected", receiver.decrypt(e2, e2.length));
        assertEquals(errorsBefore + 1, receiver.getRxDecryptErrors());
    }

    /**
     * Regression test for L186 bug: when mDecryptIV[0] >= 0x80 (negative as signed byte),
     * lost packet calculation must mask (mDecryptIV[0] & 0xFF) instead of sign-extending and adding +256.
     */
    public void testPacketLossHighByteUnsignedAccounting() throws Exception {
        CryptState sender = new CryptState();
        CryptState receiver = new CryptState();

        byte[] key = makeBytes(16, 77);
        byte[] iv = new byte[16];
        iv[0] = (byte) 0x90; // Signed byte is -112; unsigned is 144
        iv[1] = 0x02;

        initPair(sender, receiver, key, iv, makeBytes(16, 78));

        // Encrypt 5 packets (iv[0] = 0x91, 0x92, 0x93, 0x94, 0x95)
        byte[] e1 = sender.encrypt("p1".getBytes(), 2);
        sender.encrypt("p2".getBytes(), 2); // dropped
        sender.encrypt("p3".getBytes(), 2); // dropped
        sender.encrypt("p4".getBytes(), 2); // dropped
        byte[] e5 = sender.encrypt("p5".getBytes(), 2);

        assertNotNull(receiver.decrypt(e1, e1.length));
        assertEquals(0, receiver.getLost());

        assertNotNull(receiver.decrypt(e5, e5.length));
        assertEquals("Lost count across 0x91->0x95 must be 3, not 3+256", 3, receiver.getLost());
        assertEquals(2, receiver.getGood());
    }

    /**
     * Verifies lost-packet accounting across 0xFF -> 0x00 IV wraparound.
     */
    public void testPacketLossWraparoundAccounting() throws Exception {
        CryptState sender = new CryptState();
        CryptState receiver = new CryptState();

        byte[] key = makeBytes(16, 88);
        byte[] iv = new byte[16];
        iv[0] = (byte) 0xFD;
        iv[1] = 0x01;

        initPair(sender, receiver, key, iv, makeBytes(16, 89));

        byte[] eFE = sender.encrypt("fe".getBytes(), 2);
        sender.encrypt("ff".getBytes(), 2); // dropped
        sender.encrypt("00".getBytes(), 2); // dropped
        sender.encrypt("01".getBytes(), 2); // dropped
        byte[] e02 = sender.encrypt("02".getBytes(), 2);

        assertNotNull(receiver.decrypt(eFE, eFE.length));
        byte[] d02 = receiver.decrypt(e02, e02.length);
        assertNotNull(d02);
        assertTrue(Arrays.equals("02".getBytes(), d02));
        assertEquals(3, receiver.getLost());
        assertEquals((byte) 0x02, receiver.getDecryptIV()[0]);
        assertEquals((byte) 0x02, receiver.getDecryptIV()[1]);
    }

    /**
     * Verifies setDecryptIV() thread-safely resynchronizes IV and increments resync counter.
     */
    public void testSetDecryptIVResync() throws Exception {
        CryptState sender = new CryptState();
        CryptState receiver = new CryptState();

        byte[] key = makeBytes(16, 99);
        byte[] initialIv = makeBytes(16, 100);
        initPair(sender, receiver, key, initialIv, makeBytes(16, 101));

        // Sender advances far ahead (out of sync)
        for (int i = 0; i < 400; i++) {
            sender.encrypt("lost".getBytes(), 4);
        }

        // Server sends resync nonce to receiver
        byte[] syncedNonce = sender.getEncryptIV();
        receiver.setDecryptIV(syncedNonce);
        assertEquals(1, receiver.getResync());
        assertTrue(Arrays.equals(syncedNonce, receiver.getDecryptIV()));

        // Next packet from sender must decrypt cleanly
        byte[] msg = "after-resync".getBytes();
        byte[] enc = sender.encrypt(msg, msg.length);
        byte[] dec = receiver.decrypt(enc, enc.length);
        assertNotNull("Packet after setDecryptIV resync must decrypt", dec);
        assertTrue(Arrays.equals(msg, dec));
    }

    public void testTamperedPacketIncrementsDecryptErrorsAndRestoresIV() throws Exception {
        CryptState sender = new CryptState();
        CryptState receiver = new CryptState();
        initPair(sender, receiver, makeBytes(16, 11), makeBytes(16, 12), makeBytes(16, 13));

        byte[] origIv = receiver.getDecryptIV();
        byte[] enc = sender.encrypt("secret-audio-frame".getBytes(), 18);
        enc[enc.length - 1] ^= 0x01; // Corrupt ciphertext

        assertNull("Tampered packet must fail tag verification", receiver.decrypt(enc, enc.length));
        assertEquals(1, receiver.getRxDecryptErrors());
        assertTrue("Decrypt IV must be restored on tag mismatch", Arrays.equals(origIv, receiver.getDecryptIV()));
    }

    /**
     * Verifies TX encrypt and RX decrypt run concurrently on separate locks/ciphers without errors.
     */
    public void testConcurrentEncryptDecrypt() throws Exception {
        final CryptState nodeA = new CryptState();
        final CryptState nodeB = new CryptState();
        initPair(nodeA, nodeB, makeBytes(16, 55), makeBytes(16, 56), makeBytes(16, 57));

        final int iterations = 300;
        // Pre-generate B->A packets so thread 2 can decrypt on nodeA while thread 1 encrypts on nodeA
        final byte[][] incomingPlain = new byte[iterations][];
        final byte[][] incomingEnc = new byte[iterations][];
        for (int i = 0; i < iterations; i++) {
            incomingPlain[i] = makeBytes(40 + (i % 32), 1000 + i);
            incomingEnc[i] = nodeB.encrypt(incomingPlain[i], incomingPlain[i].length);
        }

        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(2);

        Thread txThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    start.await();
                    for (int i = 0; i < iterations; i++) {
                        byte[] plain = makeBytes(48, 2000 + i);
                        byte[] enc = nodeA.encrypt(plain, plain.length);
                        byte[] dec = nodeB.decrypt(enc, enc.length);
                        if (dec == null || !Arrays.equals(plain, dec)) {
                            throw new AssertionError("TX->RX mismatch at " + i);
                        }
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    done.countDown();
                }
            }
        });

        Thread rxThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    start.await();
                    for (int i = 0; i < iterations; i++) {
                        byte[] dec = nodeA.decrypt(incomingEnc[i], incomingEnc[i].length);
                        if (dec == null || !Arrays.equals(incomingPlain[i], dec)) {
                            throw new AssertionError("RX mismatch at " + i);
                        }
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    done.countDown();
                }
            }
        });

        txThread.start();
        rxThread.start();
        start.countDown();
        done.await();

        if (failure.get() != null) {
            fail("Concurrent TX/RX failed: " + failure.get());
        }
        assertEquals(iterations, nodeA.getGood());
        assertEquals(iterations, nodeB.getGood());
    }
}
