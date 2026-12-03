package se.lublin.humla.audio;

import java.util.Arrays;
import java.util.Collection;

/**
 * A simple mixer that downsamples source floating point PCM to shorts, clipping naively.
 * Iterates outer-over-sources with a reusable float accumulator to avoid per-sample Iterator allocation.
 */
public class BasicClippingShortMixer implements IAudioMixer<float[], short[]> {
    private float[] mMixBuffer;

    @Override
    public void mix(Collection<IAudioMixerSource<float[]>> sources, short[] buffer, int bufferOffset,
                    int bufferLength) {
        if (bufferLength <= 0 || sources.isEmpty()) {
            return;
        }
        if (mMixBuffer == null || mMixBuffer.length < bufferLength) {
            mMixBuffer = new float[bufferLength];
        } else {
            Arrays.fill(mMixBuffer, 0, bufferLength, 0f);
        }

        final float[] mix = mMixBuffer;
        for (IAudioMixerSource<float[]> source : sources) {
            final float[] samples = source.getSamples();
            final int limit = Math.min(bufferLength, samples.length);
            for (int i = 0; i < limit; i++) {
                mix[i] += samples[i];
            }
        }

        for (int i = 0; i < bufferLength; i++) {
            float sample = mix[i];
            if (sample > 1f) {
                sample = 1f;
            } else if (sample < -1f) {
                sample = -1f;
            }
            buffer[i + bufferOffset] = (short) (sample * Short.MAX_VALUE);
        }
    }
}
