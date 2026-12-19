package com.vlad805.fmradio.service.audio;

import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;

import androidx.annotation.NonNull;

import com.vlad805.fmradio.service.recording.PcmFormat;

/**
 * Streams captured FM PCM frames to a connected Bluetooth audio sink
 * via a non-blocking {@link AudioTrack}.
 */
final class BluetoothPcmBridge {
    private static final String TAG = "BtPcmBridge";

    private final AudioTrack mAudioTrack;
    private volatile boolean mReleased = false;

    private BluetoothPcmBridge(@NonNull final AudioTrack audioTrack) {
        mAudioTrack = audioTrack;
    }

    static BluetoothPcmBridge open(
            @NonNull final PcmFormat pcmFormat,
            @NonNull final AudioDeviceInfo bluetoothDevice
    ) {
        final int channelMask = pcmFormat.channelCount() == 1
                ? AudioFormat.CHANNEL_OUT_MONO
                : AudioFormat.CHANNEL_OUT_STEREO;

        final int minBufferBytes = AudioTrack.getMinBufferSize(
                pcmFormat.sampleRateHz(),
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT
        );

        if (minBufferBytes <= 0) {
            Log.e(TAG, "open: invalid minBufferBytes=" + minBufferBytes);
            return null;
        }

        AudioTrack track = null;
        try {
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(pcmFormat.sampleRateHz())
                            .setChannelMask(channelMask)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(minBufferBytes * 2)
                    .build();

            if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                Log.e(TAG, "open: AudioTrack failed to initialize");
                track.release();
                return null;
            }

            if (!track.setPreferredDevice(bluetoothDevice)) {
                Log.w(TAG, "open: setPreferredDevice rejected for " + bluetoothDevice.getProductName());
            }

            track.play();

            return new BluetoothPcmBridge(track);
        } catch (final Throwable t) {
            Log.e(TAG, "open: failed to start Bluetooth AudioTrack", t);

            if (track != null) {
                track.release();
            }

            return null;
        }
    }

    void write(final short[] pcm, final int length) {
        if (mReleased || pcm == null || length <= 0) {
            return;
        }

        try {
            mAudioTrack.write(pcm, 0, length, AudioTrack.WRITE_NON_BLOCKING);
        } catch (final IllegalStateException ignored) {
            // Track was stopped concurrently during teardown.
        }
    }

    void close() {
        if (mReleased) {
            return;
        }

        mReleased = true;

        try {
            mAudioTrack.pause();
            mAudioTrack.flush();
            mAudioTrack.stop();
        } catch (final IllegalStateException ignored) {
        }
        mAudioTrack.release();
    }
}
