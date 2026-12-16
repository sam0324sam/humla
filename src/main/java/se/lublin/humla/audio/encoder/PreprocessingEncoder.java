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

package se.lublin.humla.audio.encoder;

import java.nio.BufferUnderflowException;

import se.lublin.humla.audio.NativeAudio;
import se.lublin.humla.exception.NativeAudioException;
import se.lublin.humla.net.PacketBuffer;

/**
 * Wrapper performing preprocessing options on the nested encoder.
 * Uses Speex preprocessor.
 * Created by andrew on 17/04/14.
 */
public class PreprocessingEncoder implements IEncoder {
    private IEncoder mEncoder;
    private long mHandle;
    private final int mFrameSize;

    public PreprocessingEncoder(IEncoder encoder, int frameSize, int sampleRate) {
        mEncoder = encoder;
        mFrameSize = frameSize;
        mHandle = NativeAudio.speexPreprocessCreate(frameSize, sampleRate);
        if (mHandle != 0L) {
            NativeAudio.speexPreprocessCtlSetInt(mHandle, NativeAudio.SPEEX_PREPROCESS_SET_VAD, 0);
            NativeAudio.speexPreprocessCtlSetInt(mHandle, NativeAudio.SPEEX_PREPROCESS_SET_AGC, 1);
            NativeAudio.speexPreprocessCtlSetInt(mHandle, NativeAudio.SPEEX_PREPROCESS_SET_DENOISE, 1);
            NativeAudio.speexPreprocessCtlSetInt(mHandle, NativeAudio.SPEEX_PREPROCESS_SET_DEREVERB, 1);

            NativeAudio.speexPreprocessCtlSetInt(mHandle, NativeAudio.SPEEX_PREPROCESS_SET_AGC_TARGET, 30000);

            // Maximum ambient noise attenuation: -30 dB for heavy vehicle/wind noise rejection
            NativeAudio.speexPreprocessCtlSetInt(mHandle, NativeAudio.SPEEX_PREPROCESS_SET_NOISE_SUPPRESS, -30);

            // Increase VAD difficulty
            NativeAudio.speexPreprocessCtlSetInt(mHandle, NativeAudio.SPEEX_PREPROCESS_SET_PROB_START, 99);
        }
    }

    @Override
    public int encode(short[] input, int inputSize) throws NativeAudioException {
        if (mHandle != 0L) {
            NativeAudio.speexPreprocessRun(mHandle, input, Math.min(inputSize, mFrameSize));
        }
        return mEncoder.encode(input, inputSize);
    }

    @Override
    public int getBufferedFrames() {
        return mEncoder.getBufferedFrames();
    }

    @Override
    public boolean isReady() {
        return mEncoder.isReady();
    }

    @Override
    public void getEncodedData(PacketBuffer packetBuffer) throws BufferUnderflowException {
        mEncoder.getEncodedData(packetBuffer);
    }

    @Override
    public void terminate() throws NativeAudioException {
        mEncoder.terminate();
    }

    public void setEncoder(IEncoder encoder) {
        if (mEncoder != null) {
            mEncoder.destroy();
        }
        mEncoder = encoder;
    }

    @Override
    public void destroy() {
        if (mHandle != 0L) {
            NativeAudio.speexPreprocessDestroy(mHandle);
            mHandle = 0L;
        }
        if (mEncoder != null) {
            mEncoder.destroy();
            mEncoder = null;
        }
    }
}
