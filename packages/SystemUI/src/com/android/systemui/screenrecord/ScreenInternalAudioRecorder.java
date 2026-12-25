/*
 * Copyright (C) 2020 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.screenrecord;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.os.SystemClock;
import android.util.Log;
import android.util.MathUtils;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Recording internal audio
 */
public class ScreenInternalAudioRecorder {
    private static String TAG = "ScreenAudioRecorder";
    private static final int CODEC_POLL_US = 10_000;
    private static final int CODEC_TIMEOUT_MS = 1_000;
    private static final int MAX_SKEW_MS = 200;
    private static final float MIC_VOLUME_SCALE = 1.4f;
    private AudioRecord mAudioRecord;
    private AudioRecord mAudioRecordMic;
    private Config mConfig = new Config();
    private Thread mThread;
    private MediaProjection mMediaProjection;
    private MediaCodec mCodec;
    private long mPresentationTime;
    private long mTotalBytes;
    private MediaMuxer mMuxer;
    private boolean mMic;
    private volatile boolean mStarted;

    private int mTrackId = -1;

    public ScreenInternalAudioRecorder(String outFile, MediaProjection mp, boolean includeMicInput)
            throws IOException {
        mMic = includeMicInput;
        mMuxer = new MediaMuxer(outFile, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        mMediaProjection = mp;
        Log.d(TAG, "creating audio file " + outFile);
        setupSimple();
    }
    /**
     * Audio recoding configuration
     */
    public static class Config {
        public int channelOutMask = AudioFormat.CHANNEL_OUT_MONO;
        public int channelInMask = AudioFormat.CHANNEL_IN_MONO;
        public int encoding = AudioFormat.ENCODING_PCM_16BIT;
        public int sampleRate = 44100;
        public int bitRate = 196000;
        public int bufferSizeBytes = 1 << 17;
        public boolean privileged = true;
        public boolean legacy_app_looback = false;

        @Override
        public String toString() {
            return  "channelMask=" + channelOutMask
                    + "\n   encoding=" + encoding
                    + "\n sampleRate=" + sampleRate
                    + "\n bufferSize=" + bufferSizeBytes
                    + "\n privileged=" + privileged
                    + "\n legacy app looback=" + legacy_app_looback;
        }

    }

    private void setupSimple() throws IOException {
        int size = AudioRecord.getMinBufferSize(
                mConfig.sampleRate, mConfig.channelInMask,
                mConfig.encoding) * 2;

        Log.d(TAG, "audio buffer size: " + size);

        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(mConfig.encoding)
                .setSampleRate(mConfig.sampleRate)
                .setChannelMask(mConfig.channelOutMask)
                .build();

        AudioPlaybackCaptureConfiguration playbackConfig =
                new AudioPlaybackCaptureConfiguration.Builder(mMediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .build();

        mAudioRecord = new AudioRecord.Builder()
                .setAudioFormat(format)
                .setAudioPlaybackCaptureConfig(playbackConfig)
                .build();

        if (mMic) {
            mAudioRecordMic = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    mConfig.sampleRate, AudioFormat.CHANNEL_IN_MONO, mConfig.encoding, size);
        }

        mCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        MediaFormat medFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, mConfig.sampleRate, 1);
        medFormat.setInteger(MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        medFormat.setInteger(MediaFormat.KEY_BIT_RATE, mConfig.bitRate);
        medFormat.setInteger(MediaFormat.KEY_PCM_ENCODING, mConfig.encoding);
        mCodec.configure(medFormat,
                null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);

        mThread = new Thread(this::record, "ScreenAudioRecorder");
    }

    private void record() {
        int frames = mAudioRecord.getBufferSizeInFrames();
        if (mMic) {
            frames = Math.min(frames, mAudioRecordMic.getBufferSizeInFrames());
        }
        int chunk = Math.max(1, frames / 2);
        byte[] buffer = new byte[chunk * Short.BYTES];
        if (mMic) {
            if (!recordMixed(buffer, chunk)) {
                return;
            }
        } else {
            while (mStarted) {
                int bytes = mAudioRecord.read(buffer, 0, buffer.length);
                if (bytes < 0) {
                    if (mStarted) {
                        Log.e(TAG, "Audio read error: " + bytes);
                    }
                    break;
                }
                if (!encode(buffer, bytes)) {
                    return;
                }
            }
        }
        endStream();
    }

    private boolean recordMixed(byte[] buffer, int chunk) {
        // Tolerate bursty input up to MAX_SKEW_MS before filling the lagging one with silence.
        int skew = Math.max(chunk, mConfig.sampleRate * MAX_SKEW_MS / 1000);
        short[] internal = new short[skew + chunk];
        short[] mic = new short[skew + chunk];
        long idleMs = Math.max(1, chunk * 1000L / (4 * mConfig.sampleRate));
        int pendingInternal = 0;
        int pendingMic = 0;
        while (mStarted) {
            int in = mAudioRecord.read(internal, pendingInternal, chunk,
                    AudioRecord.READ_NON_BLOCKING);
            int voice = mAudioRecordMic.read(mic, pendingMic, chunk, AudioRecord.READ_NON_BLOCKING);
            if (in < 0 && voice < 0) {
                if (mStarted) {
                    Log.e(TAG, "Audio read errors: " + in + ", " + voice);
                }
                break;
            }
            if (in <= 0 && voice <= 0) {
                SystemClock.sleep(idleMs);
                continue;
            }

            int internalCount = pendingInternal + Math.max(in, 0);
            int micCount = pendingMic + Math.max(voice, 0);
            int available = Math.max(internalCount, micCount);
            int paired = Math.min(internalCount, micCount);
            // Do not let a stalled input block the other recorder indefinitely.
            int mixed = in < 0 || voice < 0
                    ? Math.min(available, chunk) : Math.max(paired, available - skew);
            if (mixed > internalCount) {
                Arrays.fill(internal, internalCount, mixed, (short) 0);
                internalCount = mixed;
            }
            if (mixed > micCount) {
                Arrays.fill(mic, micCount, mixed, (short) 0);
                micCount = mixed;
            }
            mix(internal, mic, buffer, mixed);
            if (!encode(buffer, mixed * Short.BYTES)) {
                return false;
            }
            pendingInternal = internalCount - mixed;
            pendingMic = micCount - mixed;
            System.arraycopy(internal, mixed, internal, 0, pendingInternal);
            System.arraycopy(mic, mixed, mic, 0, pendingMic);
        }
        int tail = Math.max(pendingInternal, pendingMic);
        Arrays.fill(internal, pendingInternal, tail, (short) 0);
        Arrays.fill(mic, pendingMic, tail, (short) 0);
        // The tail can be as long as the skew, so it may not fit in the buffer at once.
        while (tail > 0) {
            int count = Math.min(tail, chunk);
            mix(internal, mic, buffer, count);
            if (!encode(buffer, count * Short.BYTES)) {
                return false;
            }
            tail -= count;
            System.arraycopy(internal, count, internal, 0, tail);
            System.arraycopy(mic, count, mic, 0, tail);
        }
        return true;
    }

    private void mix(short[] internal, short[] mic, byte[] dst, int sizeShorts) {
        for (int i = 0; i < sizeShorts; i++) {
            int voice = MathUtils.constrain((int) (mic[i] * MIC_VOLUME_SCALE),
                    Short.MIN_VALUE, Short.MAX_VALUE);
            int sum = MathUtils.constrain(internal[i] + voice, Short.MIN_VALUE, Short.MAX_VALUE);
            int byteIndex = i * 2;
            dst[byteIndex] = (byte) (sum & 0xff);
            dst[byteIndex + 1] = (byte) ((sum >> 8) & 0xff);
        }
    }

    private int acquireInputBuffer() {
        long deadline = SystemClock.elapsedRealtime() + CODEC_TIMEOUT_MS;
        do {
            int index = mCodec.dequeueInputBuffer(CODEC_POLL_US);
            if (index >= 0) {
                return index;
            }
            writeOutput(false);
        } while (SystemClock.elapsedRealtime() < deadline);
        Log.e(TAG, "Timed out waiting for an AAC input buffer");
        return MediaCodec.INFO_TRY_AGAIN_LATER;
    }

    private boolean encode(byte[] buffer, int readBytes) {
        int offset = 0;
        while (offset < readBytes) {
            int index = acquireInputBuffer();
            if (index < 0) {
                return false;
            }
            ByteBuffer input = mCodec.getInputBuffer(index);
            input.clear();
            int count = Math.min(readBytes - offset, input.remaining());
            if (count == 0) {
                Log.e(TAG, "Empty AAC input buffer");
                return false;
            }
            input.put(buffer, offset, count);
            mCodec.queueInputBuffer(index, 0, count, mPresentationTime, 0);
            offset += count;
            mTotalBytes += count;
            mPresentationTime = 1000000L * (mTotalBytes / Short.BYTES) / mConfig.sampleRate;
            writeOutput(false);
        }
        return true;
    }

    private void endStream() {
        int index = acquireInputBuffer();
        if (index >= 0) {
            mCodec.queueInputBuffer(index, 0, 0, mPresentationTime,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            writeOutput(true);
        }
    }

    private void writeOutput(boolean waitForEos) {
        long deadline = SystemClock.elapsedRealtime() + CODEC_TIMEOUT_MS;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        do {
            int index = mCodec.dequeueOutputBuffer(info, waitForEos ? CODEC_POLL_US : 0);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                mTrackId = mMuxer.addTrack(mCodec.getOutputFormat());
                mMuxer.start();
            } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!waitForEos) {
                    return;
                }
            } else if (index >= 0) {
                try {
                    if (mTrackId >= 0 && info.size > 0
                            && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        mMuxer.writeSampleData(mTrackId, mCodec.getOutputBuffer(index), info);
                    }
                } finally {
                    mCodec.releaseOutputBuffer(index, false);
                }
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    return;
                }
            }
        } while (SystemClock.elapsedRealtime() < deadline);
        Log.e(TAG, "Timed out draining AAC output");
    }

    public synchronized void start() {
        if (mThread == null) {
            throw new IllegalStateException("Recording stopped and can't restart (single use)");
        }
        if (mStarted) {
            throw new IllegalStateException("Recording already started");
        }
        try {
            mCodec.start();
            startInput(mAudioRecord);
            if (mMic) {
                startInput(mAudioRecordMic);
            }
            mStarted = true;
            mThread.start();
        } catch (RuntimeException e) {
            mStarted = false;
            release();
            throw e;
        }
    }

    private static void startInput(AudioRecord input) {
        input.startRecording();
        if (input.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            throw new IllegalStateException("Audio recording failed to start");
        }
    }

    public synchronized void end() {
        if (!mStarted) {
            return;
        }
        // Keep the reader draining both inputs until they have stopped.
        try {
            if (mMic) {
                mAudioRecordMic.stop();
            }
            mAudioRecord.stop();
        } finally {
            mStarted = false;
            finishRecording();
        }
    }

    private void finishRecording() {
        boolean interrupted = false;
        while (mThread.isAlive()) {
            try {
                mThread.join();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        try {
            mCodec.stop();
            if (mTrackId >= 0) {
                mMuxer.stop();
            }
        } finally {
            release();
        }
    }

    private void release() {
        mThread = null;
        mAudioRecord.release();
        if (mMic) {
            mAudioRecordMic.release();
        }
        mCodec.release();
        mMuxer.release();
    }
}
