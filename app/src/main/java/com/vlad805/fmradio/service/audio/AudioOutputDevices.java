package com.vlad805.fmradio.service.audio;

import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Inspects connected output devices via {@link AudioManager} to resolve
 * the initial FM output route and detect available Bluetooth audio sinks.
 */
public final class AudioOutputDevices {
    private AudioOutputDevices() {
    }

    @NonNull
    public static AudioRouteController.ConnectedDevices snapshot(@Nullable final AudioManager audioManager) {
        if (audioManager == null) {
            return AudioRouteController.ConnectedDevices.NONE;
        }

        final AudioDeviceInfo[] outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        return new AudioRouteController.ConnectedDevices(
                hasWiredHeadphones(outputs),
                findBluetoothOutputDevice(outputs) != null
        );
    }

    public static boolean hasWiredHeadphones(@Nullable final AudioManager audioManager) {
        if (audioManager == null) {
            return false;
        }

        return hasWiredHeadphones(audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS));
    }

    static boolean hasWiredHeadphones(@Nullable final AudioDeviceInfo[] devices) {
        if (devices == null) {
            return false;
        }

        for (final AudioDeviceInfo device : devices) {
            if (device != null && isWiredHeadphoneType(device.getType())) {
                return true;
            }
        }

        return false;
    }

    @Nullable
    public static AudioDeviceInfo findBluetoothOutputDevice(@Nullable final AudioManager audioManager) {
        if (audioManager == null) {
            return null;
        }

        return findBluetoothOutputDevice(audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS));
    }

    @Nullable
    static AudioDeviceInfo findBluetoothOutputDevice(@Nullable final AudioDeviceInfo[] devices) {
        if (devices == null) {
            return null;
        }

        AudioDeviceInfo fallback = null;

        for (final AudioDeviceInfo device : devices) {
            if (device == null) {
                continue;
            }

            final int type = device.getType();

            if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                return device;
            }

            if (isBluetoothMediaType(type) && fallback == null) {
                fallback = device;
            }
        }

        return fallback;
    }

    @Nullable
    public static AudioDeviceInfo findOutputDevice(
            @Nullable final AudioManager audioManager,
            @NonNull final AudioOutput output
    ) {
        if (audioManager == null) {
            return null;
        }

        final AudioDeviceInfo[] devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);

        switch (output) {
            case BLUETOOTH: {
                return findBluetoothOutputDevice(devices);
            }

            case HEADPHONES: {
                for (final AudioDeviceInfo device : devices) {
                    if (device != null && isWiredHeadphoneType(device.getType())) {
                        return device;
                    }
                }

                return null;
            }

            case SPEAKER: {
                for (final AudioDeviceInfo device : devices) {
                    if (device != null && device.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                        return device;
                    }
                }

                return null;
            }

            default: {
                return null;
            }
        }
    }

    @Nullable
    public static AudioDeviceInfo findLocalOutputDevice(@Nullable final AudioManager audioManager) {
        if (audioManager == null) {
            return null;
        }

        final AudioDeviceInfo[] devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        AudioDeviceInfo speaker = null;

        for (final AudioDeviceInfo device : devices) {
            if (device == null) {
                continue;
            }

            final int type = device.getType();

            if (isWiredHeadphoneType(type)) {
                return device;
            }

            if (type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER && speaker == null) {
                speaker = device;
            }
        }
        return speaker;
    }

    @NonNull
    public static AudioOutput resolveDefaultOutput(@Nullable final AudioManager audioManager) {
        return hasWiredHeadphones(audioManager) ? AudioOutput.HEADPHONES : AudioOutput.SPEAKER;
    }

    static boolean isWiredHeadphoneType(final int deviceType) {
        return (
                deviceType == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                deviceType == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
        );
    }

    static boolean isBluetoothMediaType(final int deviceType) {
        if (deviceType == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
            return true;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && deviceType == AudioDeviceInfo.TYPE_HEARING_AID) {
            return true;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return (
                    deviceType == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    deviceType == AudioDeviceInfo.TYPE_BLE_SPEAKER
            );
        }

        return false;
    }
}
