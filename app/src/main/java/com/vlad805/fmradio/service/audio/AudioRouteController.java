package com.vlad805.fmradio.service.audio;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Objects;

/**
 * Pure, platform-agnostic state machine that owns all FM audio output route decisions:
 * initial route resolution on playback start, manual user switches, automatic switching
 * when wired headphones are plugged in, and configurable stop-or-speaker fallback when
 * the active wired headset or Bluetooth sink disconnects.
 *
 * <p>Because it operates exclusively on {@link ConnectedDevices} snapshots, initial
 * {@code AudioDeviceCallback.onAudioDevicesAdded} bursts and duplicate input/output
 * events are deduplicated cleanly without spurious route flips.
 */
public final class AudioRouteController {
    /**
     * Policy applied when the currently active headset (wired or Bluetooth) disconnects.
     */
    public enum DisconnectBehavior {
        /** Stop FM playback so audio never blasts unexpectedly from the phone speaker. */
        STOP_PLAYBACK,
        /** Fall back to wired headphones (if connected after BT loss) or built-in speaker. */
        SWITCH_TO_SPEAKER
    }

    /**
     * Immutable snapshot of connected audio output devices relevant to FM routing.
     */
    public static final class ConnectedDevices {
        public static final ConnectedDevices NONE = new ConnectedDevices(false, false);

        public final boolean hasWiredHeadphones;
        public final boolean hasBluetooth;

        public ConnectedDevices(final boolean hasWiredHeadphones, final boolean hasBluetooth) {
            this.hasWiredHeadphones = hasWiredHeadphones;
            this.hasBluetooth = hasBluetooth;
        }

        public boolean supports(@NonNull final AudioOutput output) {
            switch (output) {
                case HEADPHONES:
                    return hasWiredHeadphones;

                case BLUETOOTH:
                    return hasBluetooth;

                case SPEAKER:
                default:
                    return true;
            }
        }

        @Override
        public boolean equals(final Object o) {
            if (this == o) {
                return true;
            }

            if (!(o instanceof ConnectedDevices)) {
                return false;
            }

            final ConnectedDevices that = (ConnectedDevices) o;
            return hasWiredHeadphones == that.hasWiredHeadphones
                    && hasBluetooth == that.hasBluetooth;
        }

        @Override
        public int hashCode() {
            return Objects.hash(hasWiredHeadphones, hasBluetooth);
        }

        @NonNull
        @Override
        public String toString() {
            return "ConnectedDevices{wired=" + hasWiredHeadphones + ", bt=" + hasBluetooth + "}";
        }
    }

    /**
     * Action the audio service must take in response to a routing event.
     */
    public static final class Decision {
        public enum Action {
            NONE,
            APPLY_OUTPUT,
            STOP_PLAYBACK
        }

        @NonNull
        public final Action action;
        @Nullable
        public final AudioOutput targetOutput;
        @Nullable
        public final AudioOutput previousOutput;

        private Decision(
                @NonNull final Action action,
                @Nullable final AudioOutput targetOutput,
                @Nullable final AudioOutput previousOutput
        ) {
            this.action = action;
            this.targetOutput = targetOutput;
            this.previousOutput = previousOutput;
        }

        @NonNull
        public static Decision none() {
            return new Decision(Action.NONE, null, null);
        }

        @NonNull
        public static Decision applyOutput(
                @NonNull final AudioOutput targetOutput,
                @Nullable final AudioOutput previousOutput
        ) {
            return new Decision(Action.APPLY_OUTPUT, targetOutput, previousOutput);
        }

        @NonNull
        public static Decision stopPlayback() {
            return new Decision(Action.STOP_PLAYBACK, null, null);
        }
    }

    @NonNull
    private ConnectedDevices mDevices;
    @NonNull
    private AudioOutput mCurrentOutput;
    @NonNull
    private DisconnectBehavior mDisconnectBehavior;

    public AudioRouteController(
            @NonNull final ConnectedDevices initialDevices,
            @NonNull final DisconnectBehavior disconnectBehavior
    ) {
        mDevices = initialDevices;
        mDisconnectBehavior = disconnectBehavior;
        mCurrentOutput = resolveDefaultOutput(initialDevices);
    }

    @NonNull
    public static AudioOutput resolveDefaultOutput(@NonNull final ConnectedDevices devices) {
        return devices.hasWiredHeadphones ? AudioOutput.HEADPHONES : AudioOutput.SPEAKER;
    }

    @NonNull
    public synchronized AudioOutput getCurrentOutput() {
        return mCurrentOutput;
    }

    @NonNull
    public synchronized ConnectedDevices getConnectedDevices() {
        return mDevices;
    }

    @NonNull
    public synchronized DisconnectBehavior getDisconnectBehavior() {
        return mDisconnectBehavior;
    }

    public synchronized void setDisconnectBehavior(@NonNull final DisconnectBehavior behavior) {
        mDisconnectBehavior = behavior;
    }

    /**
     * Resolves the initial output route when FM playback starts. Always matches
     * the real connected hardware ({@link AudioOutput#HEADPHONES} if wired headphones
     * are plugged in, otherwise {@link AudioOutput#SPEAKER}) so hardware routing and UI
     * start in sync even after a previous Bluetooth session or offline plug/unplug.
     */
    @NonNull
    public synchronized Decision onPlaybackStart(@NonNull final ConnectedDevices devices) {
        final AudioOutput previous = mCurrentOutput;
        mDevices = devices;
        mCurrentOutput = resolveDefaultOutput(devices);
        return Decision.applyOutput(mCurrentOutput, previous);
    }

    /**
     * Resets transient Bluetooth state when playback stops.
     */
    public synchronized void onPlaybackStop() {
        if (mCurrentOutput == AudioOutput.BLUETOOTH) {
            mCurrentOutput = resolveDefaultOutput(mDevices);
        }
    }

    /**
     * Handles an explicit output selection by the user.
     */
    @NonNull
    public synchronized Decision onUserSelect(
            @NonNull final AudioOutput requested,
            @NonNull final ConnectedDevices devices
    ) {
        mDevices = devices;

        if (!devices.supports(requested)) {
            return Decision.none();
        }

        if (requested == mCurrentOutput) {
            return Decision.none();
        }

        final AudioOutput previous = mCurrentOutput;
        mCurrentOutput = requested;
        return Decision.applyOutput(requested, previous);
    }

    /**
     * Reverts the active output after a failed route application (for example,
     * Bluetooth PCM bridge initialization failure or unexpected FM capture loss).
     */
    @NonNull
    public synchronized AudioOutput onApplyFailed(
            @Nullable final AudioOutput fallback,
            @NonNull final ConnectedDevices devices
    ) {
        mDevices = devices;

        if (fallback != null && fallback != AudioOutput.BLUETOOTH && devices.supports(fallback)) {
            mCurrentOutput = fallback;
        } else {
            mCurrentOutput = resolveDefaultOutput(devices);
        }

        return mCurrentOutput;
    }

    /**
     * Handles a live change in connected output devices while FM audio is active.
     */
    @NonNull
    public synchronized Decision onDevicesChanged(@NonNull final ConnectedDevices newDevices) {
        final ConnectedDevices previousDevices = mDevices;
        mDevices = newDevices;

        if (previousDevices.equals(newDevices)) {
            return Decision.none();
        }

        final boolean wiredPlugged = !previousDevices.hasWiredHeadphones && newDevices.hasWiredHeadphones;
        final boolean wiredUnplugged = previousDevices.hasWiredHeadphones && !newDevices.hasWiredHeadphones;
        final boolean btDisconnected = previousDevices.hasBluetooth && !newDevices.hasBluetooth;

        if (mCurrentOutput == AudioOutput.BLUETOOTH && btDisconnected) {
            if (newDevices.hasWiredHeadphones) {
                mCurrentOutput = AudioOutput.HEADPHONES;
                return Decision.applyOutput(AudioOutput.HEADPHONES, AudioOutput.BLUETOOTH);
            }

            if (mDisconnectBehavior == DisconnectBehavior.STOP_PLAYBACK) {
                mCurrentOutput = AudioOutput.SPEAKER;
                return Decision.stopPlayback();
            }

            mCurrentOutput = AudioOutput.SPEAKER;
            return Decision.applyOutput(AudioOutput.SPEAKER, AudioOutput.BLUETOOTH);
        }

        if (mCurrentOutput == AudioOutput.HEADPHONES && wiredUnplugged) {
            if (mDisconnectBehavior == DisconnectBehavior.STOP_PLAYBACK) {
                mCurrentOutput = AudioOutput.SPEAKER;
                return Decision.stopPlayback();
            }

            mCurrentOutput = AudioOutput.SPEAKER;
            return Decision.applyOutput(AudioOutput.SPEAKER, AudioOutput.HEADPHONES);
        }

        if (mCurrentOutput == AudioOutput.SPEAKER && wiredPlugged) {
            mCurrentOutput = AudioOutput.HEADPHONES;
            return Decision.applyOutput(AudioOutput.HEADPHONES, AudioOutput.SPEAKER);
        }

        return Decision.none();
    }
}
