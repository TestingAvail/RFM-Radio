package com.vlad805.fmradio.helper;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;

import com.vlad805.fmradio.Storage;
import com.vlad805.fmradio.enums.TunerDriver;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.util.Locale;

public final class TunerDriverDetector {
    private static final String SYSFS_RADIO0_NAME_PATH = "/sys/class/video4linux/radio0/name";
    private static final String SYSFS_RADIO0_DRIVER_LINK_PATH =
            "/sys/class/video4linux/radio0/device/driver";

    private TunerDriverDetector() {}

    public static TunerDriver getTunerDriver() {
        final TunerDriver sysfsDriver = getKnownSysfsDriver();
        if (sysfsDriver != null) {
            return sysfsDriver;
        }
        return classifyTunerDriver(readV4l2DriverName(), hasDevRadio0(), hasFmHeliumLibrary());
    }

    public static boolean isDeviceSupported() {
        return getTunerDriver() != TunerDriver.NONE;
    }

    /**
     * Resolves the active TunerDriver. A currently visible, recognized sysfs
     * backend takes precedence over the persisted native probe result: the latter
     * can be stale after an app/native-binary update. The native-reported value
     * remains the fallback when SELinux hides both sysfs identifiers.
     */
    public static TunerDriver getTunerDriver(final Context context) {
        final TunerDriver sysfsDriver = getKnownSysfsDriver();
        final Storage storage = context != null ? Storage.get(context) : null;
        final String stored = storage != null ? storage.getDetectedBackend() : "";
        final TunerDriver persisted = fromNativeBackend(stored);
        final TunerDriver fallback = classifyTunerDriver(
                readV4l2DriverName(),
                hasDevRadio0(),
                hasFmHeliumLibrary()
        );

        final TunerDriver resolved = resolveContextBackend(sysfsDriver, persisted, fallback);
        if (
                storage != null &&
                sysfsDriver == TunerDriver.V4L2_RTC6226 &&
                !TunerDriver.V4L2_RTC6226.name().equals(stored)
        ) {
            // RTC6226's bound-driver link is the hardware-specific signal that
            // fixes the Sony sysfs-name permission/identity edge case.
            storage.setDetectedBackend(TunerDriver.V4L2_RTC6226.name());
        }
        return resolved;
    }

    public static boolean hasDevRadio0() {
        return new File("/dev/radio0").exists();
    }

    /**
     * An FM device node without readable sysfs identity is ambiguous when the
     * saved backend is missing or is only the legacy generic-QCOM fallback.
     * Re-run the existing privileged native probe so upgraded installs can
     * resolve the actual bound driver even when onboarding was already skipped.
     */
    public static boolean requiresNativeBackendProbe(final Context context) {
        if (context == null) {
            return false;
        }
        final String stored = Storage.get(context).getDetectedBackend();
        return shouldProbeNativeBackend(
                hasDevRadio0(),
                readV4l2DriverName(),
                readV4l2DriverLink(),
                fromNativeBackend(stored)
        );
    }

    static boolean shouldProbeNativeBackend(
            final boolean hasDevRadio0,
            final String v4l2DriverName,
            final String v4l2DriverLink,
            final TunerDriver persistedDriver
    ) {
        return (
                hasDevRadio0 &&
                (v4l2DriverName == null || v4l2DriverName.trim().isEmpty()) &&
                (v4l2DriverLink == null || v4l2DriverLink.trim().isEmpty()) &&
                (
                        persistedDriver == null ||
                        persistedDriver == TunerDriver.NONE ||
                        persistedDriver == TunerDriver.V4L2_QCOM
                )
        );
    }

    /**
     * Allowlist check mirroring native detect_backend_kind(): Qualcomm
     * V4L2 driver families ("iris", "tavarua") are treated as compatible.
     */
    public static boolean isQualcommV4l2DriverName(final String name) {
        if (name == null) {
            return false;
        }
        final String normalized = name.trim().toLowerCase(Locale.US);
        if (normalized.isEmpty()) {
            return false;
        }
        return (
                normalized.contains("iris") ||
                normalized.contains("tavarua")
        );
    }

    /** Matches Richwave RTC6226 FM driver names and bound-driver symlinks. */
    public static boolean isRtc6226DriverName(final String name) {
        if (name == null) {
            return false;
        }
        return name.trim().toLowerCase(Locale.US).contains("rtc6226");
    }

    /** Matches Samsung Exynos S610 FM driver name ("s610-radio"). */
    public static boolean isSamsungS610DriverName(final String name) {
        if (name == null) {
            return false;
        }
        return name.trim().toLowerCase(Locale.US).contains("s610");
    }

    /**
     * Maps the native ready handshake "backend" token to the active TunerDriver,
     * returning null if absent, "none", or unrecognized so callers keep fallback.
     */
    public static TunerDriver fromNativeBackend(final String backend) {
        if (backend == null) {
            return null;
        }
        switch (backend.trim().toLowerCase(Locale.US)) {
            case "v4l2_qcom":
                return TunerDriver.V4L2_QCOM;
            case "v4l2_rtc6226":
                return TunerDriver.V4L2_RTC6226;
            case "v4l2_exynos":
                return TunerDriver.V4L2_EXYNOS;
            case "hal_helium":
                return TunerDriver.HAL_HELIUM;
            default:
                return null;
        }
    }

    /**
     * Resolves the active backend from the provisional unprivileged guess and the
     * native ready handshake token. A recognized token overrides the guess, an
     * explicit "none" resolves to NONE, and an absent or unknown token preserves
     * the provisional guess.
     */
    public static TunerDriver resolveNativeBackend(
            final TunerDriver detectedDriver,
            final String reportedBackend
    ) {
        final TunerDriver fallback = detectedDriver != null ? detectedDriver : TunerDriver.NONE;
        if (reportedBackend == null) {
            return fallback;
        }
        final String normalized = reportedBackend.trim().toLowerCase(Locale.US);
        if (normalized.isEmpty()) {
            return fallback;
        }
        if ("none".equals(normalized)) {
            return TunerDriver.NONE;
        }
        final TunerDriver parsed = fromNativeBackend(normalized);
        return parsed != null ? parsed : fallback;
    }

    /**
     * Resolves the active backend from the live sysfs result, persisted native
     * result, and legacy fallback in that order. NONE is not treated as a
     * positive identification and therefore cannot hide a valid fallback.
     */
    static TunerDriver resolveContextBackend(
            final TunerDriver sysfsDriver,
            final TunerDriver persistedDriver,
            final TunerDriver fallbackDriver
    ) {
        // The RTC6226 driver link is an explicit chip identity and must fix an
        // old cached generic-QCOM result. For other identities the native probe
        // remains authoritative because it runs with root privileges and may
        // see sysfs nodes hidden from the app process.
        if (sysfsDriver == TunerDriver.V4L2_RTC6226) {
            return TunerDriver.V4L2_RTC6226;
        }
        if (persistedDriver != null && persistedDriver != TunerDriver.NONE) {
            return persistedDriver;
        }
        if (sysfsDriver != null && sysfsDriver != TunerDriver.NONE) {
            return sysfsDriver;
        }
        return fallbackDriver != null ? fallbackDriver : TunerDriver.NONE;
    }

    /**
     * Classifies the known V4L2 devices using the same precedence as native:
     * prefer the RTC6226 bound-driver link, then classify radio0/name. Returns
     * null when the available sysfs data is not a recognized device identity.
     */
    static TunerDriver classifyKnownSysfsDriver(
            final String v4l2DriverName,
            final String v4l2DriverLink,
            final boolean hasDevRadio0
    ) {
        if (!hasDevRadio0) {
            return null;
        }
        if (isRtc6226DriverName(v4l2DriverLink)) {
            return TunerDriver.V4L2_RTC6226;
        }
        if (isRtc6226DriverName(v4l2DriverName)) {
            return TunerDriver.V4L2_RTC6226;
        }
        if (isQualcommV4l2DriverName(v4l2DriverName)) {
            return TunerDriver.V4L2_QCOM;
        }
        if (isSamsungS610DriverName(v4l2DriverName)) {
            return TunerDriver.V4L2_EXYNOS;
        }
        return null;
    }

    /**
     * Classifies the active backend from optional sysfs driver name, /dev/radio0
     * presence, and fm_helium.so presence. Null v4l2DriverName represents an absent
     * or unreadable sysfs node (e.g. under SELinux in the unprivileged app process).
     */
    static TunerDriver classifyTunerDriver(
            final String v4l2DriverName,
            final boolean hasDevRadio0,
            final boolean hasFmHeliumLibrary
    ) {
        if (v4l2DriverName != null) {
            if (hasDevRadio0 && isRtc6226DriverName(v4l2DriverName)) {
                return TunerDriver.V4L2_RTC6226;
            }
            if (hasDevRadio0 && isQualcommV4l2DriverName(v4l2DriverName)) {
                return TunerDriver.V4L2_QCOM;
            }
            if (hasDevRadio0 && isSamsungS610DriverName(v4l2DriverName)) {
                return TunerDriver.V4L2_EXYNOS;
            }
            return hasFmHeliumLibrary ? TunerDriver.HAL_HELIUM : TunerDriver.NONE;
        }

        if (hasDevRadio0) {
            return TunerDriver.V4L2_QCOM;
        }

        return hasFmHeliumLibrary ? TunerDriver.HAL_HELIUM : TunerDriver.NONE;
    }

    private static TunerDriver getKnownSysfsDriver() {
        return classifyKnownSysfsDriver(
                readV4l2DriverName(),
                readV4l2DriverLink(),
                hasDevRadio0()
        );
    }

    private static String readV4l2DriverName() {
        return readV4l2DriverName(new File(SYSFS_RADIO0_NAME_PATH));
    }

    static String readV4l2DriverName(final File sysfsFile) {
        try {
            if (!sysfsFile.exists()) {
                return null;
            }

            try (BufferedReader reader = new BufferedReader(new FileReader(sysfsFile))) {
                final String line = reader.readLine();
                return line != null ? line.trim() : "";
            }
        } catch (IOException | SecurityException ignored) {
            // SELinux may deny sysfs access to the unprivileged app process; treat
            // read/access failure as absent so the root native helper decides.
            return null;
        }
    }

    private static String readV4l2DriverLink() {
        try {
            return Os.readlink(SYSFS_RADIO0_DRIVER_LINK_PATH);
        } catch (ErrnoException | SecurityException ignored) {
            // Native fmbin still probes the same link as root when app SELinux
            // policy prevents the unprivileged process from reading it.
            return null;
        }
    }

    private static final String[] FM_HELIUM_PATHS = {
            "/vendor/lib64/fm_helium.so",
            "/vendor/lib/fm_helium.so",
            "/system/vendor/lib64/fm_helium.so",
            "/system/vendor/lib/fm_helium.so",
            "/system_ext/lib64/fm_helium.so",
            "/system_ext/lib/fm_helium.so",
            "/odm/lib64/fm_helium.so",
            "/odm/lib/fm_helium.so"
    };

    private static boolean hasFmHeliumLibrary() {
        for (final String path : FM_HELIUM_PATHS) {
            if (new File(path).exists()) {
                return true;
            }
        }

        return false;
    }
}
