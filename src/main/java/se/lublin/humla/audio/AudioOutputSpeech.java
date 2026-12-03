/*
 * Copyright (C) 2014 Andrew Comminos
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package se.lublin.humla.audio;

import android.util.Log;

import com.googlecode.javacpp.IntPointer;

import java.nio.BufferOverflowException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import se.lublin.humla.audio.javacpp.Opus;
import se.lublin.humla.audio.javacpp.Speex;
import se.lublin.humla.exception.NativeAudioException;
import se.lublin.humla.model.TalkState;
import se.lublin.humla.model.User;
import se.lublin.humla.net.HumlaUDPMessageType;
import se.lublin.humla.net.PacketBuffer;
import se.lublin.humla.protocol.AudioHandler;

/**
 * Created by andrew on 16/07/13.
 */
public class AudioOutputSpeech implements Callable<AudioOutputSpeech.Result> {
    private static final String TAG = "AudioOutputSpeech";

    interface TalkStateListener {
        void onTalkStateUpdated(int session, TalkState state);
    }

    private IDecoder mDecoder;
    private Speex.JitterBuffer mJitterBuffer;
    private final Object mJitterLock = new Object();
    private final Object mDecoderLock = new Object();
    private final AtomicBoolean mDestroyed = new AtomicBoolean(false);

    private final User mUser;
    private final HumlaUDPMessageType mCodec;
    private int mAudioBufferSize = AudioHandler.FRAME_SIZE;
    private int mRequestedSamples; // Number of samples requested

    // State-specific
    private float[] mBuffer;
    private float[] mOut;
    private float[] mFadeOut;
    private float[] mFadeIn;
    private final Queue<ByteBuffer> mFrames = new ConcurrentLinkedQueue<>();
    private int mMissCount = 0;
    private boolean mHasTerminator = false;
    private boolean mLastAlive = true;
    private int mBufferFilled, mLastConsume = 0;
    private int ucFlags;
    private IntPointer avail = new IntPointer(1);
    private IntPointer mDelayPointer = new IntPointer(1);
    private final ByteBuffer mDirectPacketBuffer = ByteBuffer.allocateDirect(4096);
    private ByteBuffer mPutDirectBuffer = ByteBuffer.allocateDirect(4096);
    private byte[] mOpusHeaderScratch = new byte[1024];
    private Speex.JitterBufferPacket mPutPacket;
    private Speex.JitterBufferPacket mGetPacket;
    private TalkState mLastReportedTalkState = null;

    // Lightweight RX quality counters (logged once on destroy to distinguish network vs mic issues)
    private int mPutPackets = 0;
    private int mExpectedNextSeq = -1;
    private int mLostFrames = 0;
    private int mMaxSeqGap = 0;
    private int mOkPackets = 0;
    private int mMissTicks = 0;
    private int mMaxConsecMiss = 0;
    private boolean mEndedByTerminator = false;

    private final TalkStateListener mTalkStateListener;
    private final AtomicLong mJitterMissingFrames;
    private final AtomicLong mOpusDecodeAvgUs;

    public AudioOutputSpeech(User user, HumlaUDPMessageType codec, int requestedSamples, TalkStateListener listener) throws NativeAudioException {
        this(user, codec, requestedSamples, listener, null, null);
    }

    public AudioOutputSpeech(User user, HumlaUDPMessageType codec, int requestedSamples,
                             TalkStateListener listener,
                             AtomicLong jitterMissingFrames,
                             AtomicLong opusDecodeAvgUs) throws NativeAudioException {
        // TODO: consider implementing resampling if some Android devices not support 48kHz?
        mUser = user;
        mCodec = codec;
        mRequestedSamples = requestedSamples;
        mTalkStateListener = listener;
        mJitterMissingFrames = jitterMissingFrames;
        mOpusDecodeAvgUs = opusDecodeAvgUs;
        switch (codec) {
            case UDPVoiceOpus:
                mAudioBufferSize *= 12;
                mDecoder = new Opus.OpusDecoder(AudioHandler.SAMPLE_RATE, 1);
                break;
            case UDPVoiceSpeex:
                mDecoder = new Speex.SpeexDecoder();
                break;
            default:
                throw new NativeAudioException("Unsupported legacy codec (Opus-only build): " + codec);
        }

        mBuffer = new float[mAudioBufferSize * 2]; // Make initial buffer size larger so we can save performance by not resizing at runtime.
        mOut = new float[mAudioBufferSize];
        mFadeIn = new float[AudioHandler.FRAME_SIZE];
        mFadeOut = new float[AudioHandler.FRAME_SIZE];

        // Sine function to represent fade in/out. Period is FRAME_SIZE.
        float mul = (float) (Math.PI / (2.0 * (float) AudioHandler.FRAME_SIZE));
        for (int i = 0; i < AudioHandler.FRAME_SIZE; i++) {
            mFadeIn[i] = mFadeOut[AudioHandler.FRAME_SIZE - i - 1] = (float) Math.sin((float) i * mul);
        }

        mJitterBuffer = new Speex.JitterBuffer(AudioHandler.FRAME_SIZE);
        // Balanced walkie-talkie jitter margin: 70ms (7 x 10ms frames) absorbs Wi-Fi PSM / 4G jitter
        // bursts without premature frame-skipping while staying 30ms leaner than upstream 100ms.
        IntPointer margin = new IntPointer(1);
        try {
            margin.put(7 * AudioHandler.FRAME_SIZE);
            mJitterBuffer.control(Speex.JitterBuffer.JITTER_BUFFER_SET_MARGIN, margin);
        } finally {
            margin.deallocate();
        }

        mPutPacket = new Speex.JitterBufferPacket(mPutDirectBuffer, 0, 0, 0, 0, 0);
        mGetPacket = new Speex.JitterBufferPacket(mDirectPacketBuffer, 4096, 0, 0, 0, 0);
    }

    public boolean isDestroyed() {
        return mDestroyed.get();
    }

    public void addFrameToBuffer(PacketBuffer pb, byte flags, int seq) {
        if (mDestroyed.get() || pb == null || pb.capacity() < 2) {
            return;
        }

        synchronized (mJitterLock) {
            if (mDestroyed.get() || mJitterBuffer == null || mPutPacket == null) {
                return;
            }
            try {
                int samples = 0;
                if (mCodec == HumlaUDPMessageType.UDPVoiceOpus) {
                    long header = pb.readLong();
                    int size = (int) (header & ((1 << 13) - 1));

                    if (size > 0 && size <= pb.left()) {
                        if (size > mOpusHeaderScratch.length) {
                            mOpusHeaderScratch = new byte[size];
                        }
                        pb.readBytes(mOpusHeaderScratch, 0, size);

                        int frames = Opus.opus_packet_get_nb_frames(mOpusHeaderScratch, size);
                        if (frames <= 0) {
                            return;
                        }
                        int spf = Opus.opus_packet_get_samples_per_frame(mOpusHeaderScratch, AudioHandler.SAMPLE_RATE);
                        if (spf <= 0) {
                            return;
                        }
                        samples = frames * spf;
                    } else {
                        return;
                    }
                } else {
                    try {
                        int header;
                        do {
                            header = pb.next();
                            samples += AudioHandler.FRAME_SIZE;
                            pb.skip(header & 0x7f);
                        } while ((header & 0x80) > 0);
                    } catch (BufferUnderflowException e) {
                        // reached end of buffer
                    }
                }
                pb.rewind();

                int size = pb.left();
                if (size <= 0) {
                    return;
                }
                mPutPackets++;
                int framesInPacket = Math.max(1, samples / AudioHandler.FRAME_SIZE);
                if (mExpectedNextSeq >= 0 && seq > mExpectedNextSeq) {
                    int gap = seq - mExpectedNextSeq;
                    mLostFrames += gap;
                    if (gap > mMaxSeqGap) {
                        mMaxSeqGap = gap;
                    }
                }
                if (seq + framesInPacket > mExpectedNextSeq) {
                    mExpectedNextSeq = seq + framesInPacket;
                }
                if (size > mPutDirectBuffer.capacity()) {
                    mPutDirectBuffer = ByteBuffer.allocateDirect(size);
                }
                mPutDirectBuffer.clear();
                pb.copyTo(mPutDirectBuffer, size);
                mPutDirectBuffer.flip();

                mPutPacket.setData(mPutDirectBuffer);
                mPutPacket.setLength(size);
                mPutPacket.setTimestamp(AudioHandler.FRAME_SIZE * seq);
                mPutPacket.setSpan(samples);
                mPutPacket.setSequence(0);
                mPutPacket.setUserData(flags);
                mJitterBuffer.put(mPutPacket);
            } catch (BufferOverflowException | BufferUnderflowException e) {
                Log.w(TAG, "Malformed voice packet dropped for user " + mUser.getName(), e);
            }
        }
    }

    @Override
    public Result call() throws Exception {
        if (mDestroyed.get()) {
            return new Result(this, false, mBuffer, 0);
        }

        if (mBufferFilled - mLastConsume > 0) {
            // Shift over the remaining unconsumed data in the buffer.
            System.arraycopy(mBuffer, mLastConsume, mBuffer, 0, mBufferFilled - mLastConsume);
        }
        mBufferFilled -= mLastConsume;
        if (mBufferFilled < 0) {
            mBufferFilled = 0;
        }

        mLastConsume = mRequestedSamples;

        if (mBufferFilled >= mRequestedSamples) {
            return new Result(this, mLastAlive, mBuffer, mBufferFilled);
        }

        boolean nextAlive = mLastAlive;

        while (mBufferFilled < mRequestedSamples) {
            if (mDestroyed.get()) {
                return new Result(this, false, mBuffer, 0);
            }

            int decodedSamples = AudioHandler.FRAME_SIZE;
            resizeBuffer(mBufferFilled + mAudioBufferSize);

            if (!mLastAlive) {
                Arrays.fill(mOut, 0);
            } else {
                int ts;
                float availPackets;
                synchronized (mJitterLock) {
                    if (mDestroyed.get() || mJitterBuffer == null || avail == null) {
                        return new Result(this, false, mBuffer, 0);
                    }
                    avail.put(0);
                    ts = mJitterBuffer.getPointerTimestamp();
                    mJitterBuffer.control(Speex.JitterBuffer.JITTER_BUFFER_GET_AVAILABLE_COUNT, avail);
                    availPackets = (float) avail.get();
                }

                // Ensure enough packets are buffered before starting decoding to prevent metallic 'twang'
                if (ts == 0) {
                    int want = (int) Math.ceil(mUser.getAverageAvailable());
                    if (availPackets < want) {
                        mMissCount++;
                        if (mMissCount < 20) {
                            Arrays.fill(mOut, 0);
                            System.arraycopy(mOut, 0, mBuffer, mBufferFilled, decodedSamples);
                            mBufferFilled += decodedSamples;
                            continue;
                        }
                    }
                }

                if (mFrames.isEmpty()) {
                    mDirectPacketBuffer.clear();
                    ByteBuffer packet = mDirectPacketBuffer;
                    int result;
                    int packetLength = 0;
                    int packetUserData = 0;

                    synchronized (mJitterLock) {
                        if (mDestroyed.get() || mJitterBuffer == null || mGetPacket == null) {
                            return new Result(this, false, mBuffer, 0);
                        }
                        mGetPacket.setData(packet);
                        mGetPacket.setLength(packet.capacity());
                        mGetPacket.setTimestamp(0);
                        mGetPacket.setSpan(0);
                        mGetPacket.setSequence(0);
                        mGetPacket.setUserData(0);
                        result = mJitterBuffer.get(mGetPacket, null);
                        if (result == Speex.JitterBuffer.JITTER_BUFFER_OK) {
                            packetLength = mGetPacket.getLength();
                            packetUserData = mGetPacket.getUserData();
                        } else {
                            mJitterBuffer.updateDelay(mGetPacket, null);
                        }
                    }

                    if (result == Speex.JitterBuffer.JITTER_BUFFER_OK) {
                        if (packetLength >= 0 && packetLength <= packet.capacity()) {
                            packet.limit(packetLength);
                            PacketBuffer pb = new PacketBuffer(packet);

                            mOkPackets++;
                            mMissCount = 0;
                            ucFlags = packetUserData;

                            mHasTerminator = false;
                            try {
                                if (mCodec == HumlaUDPMessageType.UDPVoiceOpus) {
                                    long header = pb.readLong();
                                    int size = (int) (header & ((1 << 13) - 1));
                                    mHasTerminator = (header & (1 << 13)) > 0;

                                    ByteBuffer audioData = pb.bufferBlock(size);
                                    mFrames.add(audioData);
                                } else {
                                    int header;
                                    do {
                                        header = pb.next();
                                        int size = header & 0x7f;
                                        if (header > 0) {
                                            mFrames.add(pb.bufferBlock(size));
                                        } else {
                                            mHasTerminator = true;
                                        }
                                    } while ((header & 0x80) > 0);
                                }
                            } catch (BufferOverflowException | BufferUnderflowException e) {
                                Log.w(TAG, "Failed parsing jitter buffer packet", e);
                            }

                            if (availPackets >= mUser.getAverageAvailable()) {
                                mUser.setAverageAvailable(availPackets);
                            } else {
                                mUser.setAverageAvailable(mUser.getAverageAvailable() * 0.99f);
                            }
                        }
                    } else {
                        if (mJitterMissingFrames != null) {
                            mJitterMissingFrames.incrementAndGet();
                        }
                        mMissCount++;
                        mMissTicks++;
                        if (mMissCount > mMaxConsecMiss) {
                            mMaxConsecMiss = mMissCount;
                        }
                        // Tolerate up to 350ms transient Wi-Fi/4G jitter before tearing down the speech stream;
                        // normal PTT releases include the Opus terminator bit and still end immediately.
                        if (mMissCount > 35) {
                            nextAlive = false;
                        }
                    }
                }

                try {
                    long decodeStartNs = System.nanoTime();
                    boolean decoded = false;
                    if (!mFrames.isEmpty()) {
                        ByteBuffer data = mFrames.poll();

                        synchronized (mDecoderLock) {
                            if (mDestroyed.get() || mDecoder == null) {
                                return new Result(this, false, mBuffer, 0);
                            }
                            decodedSamples = mDecoder.decodeFloat(data, data.limit(), mOut, mAudioBufferSize);
                            decoded = true;
                        }

                        if (mFrames.isEmpty()) {
                            synchronized (mJitterLock) {
                                if (mDestroyed.get() || mJitterBuffer == null || mDelayPointer == null) {
                                    return new Result(this, false, mBuffer, 0);
                                }
                                mDelayPointer.put(0);
                                mJitterBuffer.updateDelay(null, mDelayPointer);
                            }
                        }

                        if (mFrames.isEmpty() && mHasTerminator) {
                            mEndedByTerminator = true;
                            nextAlive = false;
                        }
                    } else {
                        synchronized (mDecoderLock) {
                            if (mDestroyed.get() || mDecoder == null) {
                                return new Result(this, false, mBuffer, 0);
                            }
                            decodedSamples = mDecoder.decodeFloat(null, 0, mOut, AudioHandler.FRAME_SIZE);
                            decoded = true;
                        }
                    }
                    if (decoded && mOpusDecodeAvgUs != null) {
                        long elapsedUs = (System.nanoTime() - decodeStartNs) / 1000L;
                        updateEma(mOpusDecodeAvgUs, elapsedUs);
                    }
                } catch (NativeAudioException e) {
                    Log.w(TAG, "Decode error for user " + mUser.getName(), e);
                    decodedSamples = AudioHandler.FRAME_SIZE;
                }

                if (!nextAlive) {
                    for (int i = 0; i < AudioHandler.FRAME_SIZE; i++) {
                        mOut[i] *= mFadeOut[i];
                    }
                } else if (ts == 0) {
                    for (int i = 0; i < AudioHandler.FRAME_SIZE; i++) {
                        mOut[i] *= mFadeIn[i];
                    }
                }

                synchronized (mJitterLock) {
                    if (mDestroyed.get() || mJitterBuffer == null) {
                        return new Result(this, false, mBuffer, 0);
                    }
                    for (int i = decodedSamples / AudioHandler.FRAME_SIZE; i > 0; i--) {
                        mJitterBuffer.tick();
                    }
                }
            }

            System.arraycopy(mOut, 0, mBuffer, mBufferFilled, decodedSamples);
            mBufferFilled += decodedSamples;
        }

        if (!nextAlive) {
            ucFlags = 0xFF;
        }

        TalkState talkState;
        switch (ucFlags) {
            case 0:
                talkState = TalkState.TALKING;
                break;
            case 1:
                talkState = TalkState.SHOUTING;
                break;
            case 0xFF:
                talkState = TalkState.PASSIVE;
                break;
            default:
                talkState = TalkState.WHISPERING;
                break;
        }

        if (talkState != mLastReportedTalkState) {
            mLastReportedTalkState = talkState;
            mTalkStateListener.onTalkStateUpdated(mUser.getSession(), talkState);
        }

        boolean tmp = mLastAlive;
        mLastAlive = nextAlive;

        return new Result(this, tmp, mBuffer, mRequestedSamples);
    }

    private static void updateEma(AtomicLong avg, long sampleUs) {
        long prev = avg.get();
        long next = prev == 0L ? sampleUs : ((prev * 7L + sampleUs) / 8L);
        avg.lazySet(next);
    }

    private void resizeBuffer(int newSize) {
        if (newSize > mBuffer.length) {
            mBuffer = Arrays.copyOf(mBuffer, newSize);
        }
    }

    /**
     * Sets the preferred number of samples to return when the callable is executed.
     * @param samples The number of floating point samples to retrieve.
     */
    public void setRequestedSamples(int samples) {
        mRequestedSamples = samples;
    }

    public HumlaUDPMessageType getCodec() {
        return mCodec;
    }

    public User getUser() {
        return mUser;
    }

    public int getSession() {
        return mUser.getSession();
    }

    /**
     * Cleans up all JNI refs linked to this instance.
     * Thread-safe and idempotent.
     */
    public void destroy() {
        if (!mDestroyed.compareAndSet(false, true)) {
            return;
        }
        Log.i(TAG, "RX stats [" + (mUser != null ? mUser.getName() : "?") + "]: "
                + "put=" + mPutPackets
                + " ok=" + mOkPackets
                + " missTicks=" + mMissTicks
                + " maxConsecMiss=" + mMaxConsecMiss + "(" + (mMaxConsecMiss * 10) + "ms)"
                + " lostFrames=" + mLostFrames
                + " maxSeqGap=" + mMaxSeqGap + "(" + (mMaxSeqGap * 10) + "ms)"
                + " end=" + (mEndedByTerminator ? "terminator" : "timeout"));
        synchronized (mDecoderLock) {
            if (mDecoder != null) {
                mDecoder.destroy();
                mDecoder = null;
            }
        }
        synchronized (mJitterLock) {
            if (mJitterBuffer != null) {
                mJitterBuffer.destroy();
                mJitterBuffer = null;
            }
            if (mPutPacket != null) {
                mPutPacket.deallocate();
                mPutPacket = null;
            }
            if (mGetPacket != null) {
                mGetPacket.deallocate();
                mGetPacket = null;
            }
            if (avail != null) {
                avail.deallocate();
                avail = null;
            }
            if (mDelayPointer != null) {
                mDelayPointer.deallocate();
                mDelayPointer = null;
            }
        }
    }

    /**
     * The outcome of a decoding pass.
     */
    protected static class Result implements IAudioMixerSource<float[]> {
        private final AudioOutputSpeech mSpeechOutput;
        private final boolean mAlive;
        private final float[] mSamples;
        private final int mNumSamples;

        private Result(AudioOutputSpeech speechOutput,
                       boolean alive,
                       float[] samples,
                       int numSamples) {
            mSpeechOutput = speechOutput;
            mAlive = alive;
            mSamples = samples;
            mNumSamples = numSamples;
        }

        public AudioOutputSpeech getSpeechOutput() {
            return mSpeechOutput;
        }

        public boolean isAlive() {
            return mAlive;
        }

        public float[] getSamples() {
            return mSamples;
        }

        public int getNumSamples() {
            return mNumSamples;
        }
    }
}
