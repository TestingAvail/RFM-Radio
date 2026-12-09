package com.vlad805.fmradio.helper;

import com.vlad805.fmradio.enums.TunerDriver;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class TunerDriverDetectorTest {
    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();
    @Test
    public void allowsQualcommV4l2DriverFamilies() {
        assertTrue(TunerDriverDetector.isQualcommV4l2DriverName("radio-iris"));
        assertTrue(TunerDriverDetector.isQualcommV4l2DriverName("radio-tavarua\n"));
        assertTrue(TunerDriverDetector.isQualcommV4l2DriverName("RADIO-IRIS"));
        assertFalse(TunerDriverDetector.isQualcommV4l2DriverName("rtc6226"));

        assertEquals(
                TunerDriver.V4L2_QCOM,
                TunerDriverDetector.classifyTunerDriver("radio-iris", true, false)
        );
        assertEquals(
                TunerDriver.V4L2_QCOM,
                TunerDriverDetector.classifyTunerDriver("radio-tavarua", true, true)
        );
    }

    @Test
    public void allowsRtc6226DriverName() {
        assertTrue(TunerDriverDetector.isRtc6226DriverName("rtc6226"));
        assertTrue(TunerDriverDetector.isRtc6226DriverName("RTC6226 FM Radio\n"));
        assertFalse(TunerDriverDetector.isRtc6226DriverName("radio-iris"));
        assertFalse(TunerDriverDetector.isRtc6226DriverName(""));
        assertFalse(TunerDriverDetector.isRtc6226DriverName(null));

        assertEquals(
                TunerDriver.V4L2_RTC6226,
                TunerDriverDetector.classifyTunerDriver("rtc6226", true, false)
        );
        assertEquals(
                TunerDriver.V4L2_RTC6226,
                TunerDriverDetector.classifyTunerDriver("rtc6226", true, true)
        );
        assertEquals(
                TunerDriver.NONE,
                TunerDriverDetector.classifyTunerDriver("rtc6226", false, false)
        );
        assertEquals(
                TunerDriver.HAL_HELIUM,
                TunerDriverDetector.classifyTunerDriver("rtc6226", false, true)
        );
    }

    @Test
    public void detectsRtc6226FromBoundDriverLinkWhenNameIsHidden() {
        assertEquals(
                TunerDriver.V4L2_RTC6226,
                TunerDriverDetector.classifyKnownSysfsDriver(
                        null,
                        "/sys/bus/i2c/drivers/rtc6226",
                        true
                )
        );
        assertEquals(
                TunerDriver.V4L2_RTC6226,
                TunerDriverDetector.classifyKnownSysfsDriver(
                        "unavailable",
                        "/sys/bus/i2c/drivers/RTC6226",
                        true
                )
        );
        assertEquals(
                null,
                TunerDriverDetector.classifyKnownSysfsDriver(
                        null,
                        "/sys/bus/i2c/drivers/rtc6226",
                        false
                )
        );
    }

    @Test
    public void rtc6226BoundDriverLinkMatchesNativeDetectionPrecedence() {
        // Native detect_backend_kind() uses the RTC6226 driver link ahead of
        // radio0/name because Sony production builds may hide the name node.
        assertEquals(
                TunerDriver.V4L2_RTC6226,
                TunerDriverDetector.classifyKnownSysfsDriver(
                        "radio-iris",
                        "/sys/bus/i2c/drivers/rtc6226",
                        true
                )
        );
        assertEquals(
                TunerDriver.V4L2_QCOM,
                TunerDriverDetector.classifyKnownSysfsDriver(
                        "radio-iris",
                        "/sys/bus/i2c/drivers/iris",
                        true
                )
        );
    }

    @Test
    public void explicitRtcSysfsIdentityOverridesStaleCacheButNativeProbeRemainsAuthoritative() {
        assertEquals(
                TunerDriver.V4L2_RTC6226,
                TunerDriverDetector.resolveContextBackend(
                        TunerDriver.V4L2_RTC6226,
                        TunerDriver.V4L2_QCOM,
                        TunerDriver.V4L2_QCOM
                )
        );
        assertEquals(
                TunerDriver.V4L2_RTC6226,
                TunerDriverDetector.resolveContextBackend(
                        TunerDriver.V4L2_QCOM,
                        TunerDriver.V4L2_RTC6226,
                        TunerDriver.V4L2_QCOM
                )
        );
        assertEquals(
                TunerDriver.V4L2_RTC6226,
                TunerDriverDetector.resolveContextBackend(
                        null,
                        TunerDriver.V4L2_RTC6226,
                        TunerDriver.V4L2_QCOM
                )
        );
        assertEquals(
                TunerDriver.V4L2_QCOM,
                TunerDriverDetector.resolveContextBackend(
                        TunerDriver.NONE,
                        TunerDriver.NONE,
                        TunerDriver.V4L2_QCOM
                )
        );
    }

    @Test
    public void requestsPrivilegedProbeForAmbiguousRadio0WithMissingOrLegacyCache() {
        assertTrue(TunerDriverDetector.shouldProbeNativeBackend(
                true, null, null, TunerDriver.V4L2_QCOM
        ));
        assertTrue(TunerDriverDetector.shouldProbeNativeBackend(
                true, "", "  ", TunerDriver.V4L2_QCOM
        ));
        assertTrue(TunerDriverDetector.shouldProbeNativeBackend(
                true, null, null, null
        ));
        assertTrue(TunerDriverDetector.shouldProbeNativeBackend(
                true, null, null, TunerDriver.NONE
        ));
        assertFalse(TunerDriverDetector.shouldProbeNativeBackend(
                true, null, null, TunerDriver.V4L2_RTC6226
        ));
        assertFalse(TunerDriverDetector.shouldProbeNativeBackend(
                true, null, null, TunerDriver.V4L2_EXYNOS
        ));
        assertFalse(TunerDriverDetector.shouldProbeNativeBackend(
                true, null, null, TunerDriver.HAL_HELIUM
        ));
        assertFalse(TunerDriverDetector.shouldProbeNativeBackend(
                true, "radio-iris", null, TunerDriver.V4L2_QCOM
        ));
        assertFalse(TunerDriverDetector.shouldProbeNativeBackend(
                true, null, "/sys/bus/i2c/drivers/rtc6226", TunerDriver.V4L2_QCOM
        ));
        assertFalse(TunerDriverDetector.shouldProbeNativeBackend(
                false, null, null, TunerDriver.V4L2_QCOM
        ));
    }

    @Test
    public void allowsSamsungS610DriverName() {
        assertTrue(TunerDriverDetector.isSamsungS610DriverName("s610-radio"));
        assertTrue(TunerDriverDetector.isSamsungS610DriverName("S610-RADIO\n"));
        assertFalse(TunerDriverDetector.isSamsungS610DriverName("radio-iris"));
        assertFalse(TunerDriverDetector.isSamsungS610DriverName(""));
        assertFalse(TunerDriverDetector.isSamsungS610DriverName(null));

        assertEquals(
                TunerDriver.V4L2_EXYNOS,
                TunerDriverDetector.classifyTunerDriver("s610-radio", true, false)
        );
        // The V4L2 node wins over a present HAL library.
        assertEquals(
                TunerDriver.V4L2_EXYNOS,
                TunerDriverDetector.classifyTunerDriver("s610-radio", true, true)
        );
        assertEquals(
                TunerDriver.NONE,
                TunerDriverDetector.classifyTunerDriver("s610-radio", false, false)
        );
        assertEquals(
                TunerDriver.HAL_HELIUM,
                TunerDriverDetector.classifyTunerDriver("s610-radio", false, true)
        );
    }

    @Test
    public void rejectsUnknownAndEmptyV4l2Names() {
        assertFalse(TunerDriverDetector.isQualcommV4l2DriverName("s610"));
        assertFalse(TunerDriverDetector.isQualcommV4l2DriverName("si4709"));
        assertFalse(TunerDriverDetector.isQualcommV4l2DriverName(""));
        assertFalse(TunerDriverDetector.isQualcommV4l2DriverName("   "));
        assertFalse(TunerDriverDetector.isQualcommV4l2DriverName(null));

        assertEquals(
                TunerDriver.NONE,
                TunerDriverDetector.classifyTunerDriver("si4709", true, false)
        );
        assertEquals(
                TunerDriver.NONE,
                TunerDriverDetector.classifyTunerDriver("", true, false)
        );

        assertEquals(
                TunerDriver.HAL_HELIUM,
                TunerDriverDetector.classifyTunerDriver("si4709", true, true)
        );
    }

    @Test
    public void usesLegacyFallbackOnlyWhenSysfsNameIsAbsentOrUnreadable() {
        assertEquals(
                TunerDriver.V4L2_QCOM,
                TunerDriverDetector.classifyTunerDriver(null, true, false)
        );
        assertEquals(
                TunerDriver.HAL_HELIUM,
                TunerDriverDetector.classifyTunerDriver(null, false, true)
        );
        assertEquals(
                TunerDriver.NONE,
                TunerDriverDetector.classifyTunerDriver(null, false, false)
        );
        assertEquals(
                TunerDriver.NONE,
                TunerDriverDetector.classifyTunerDriver("radio-iris", false, false)
        );
    }

    @Test
    public void fallsBackToLegacyWhenSysfsReadFailsOrNodeIsMissing() throws IOException {
        final File missingFile = new File(tempFolder.getRoot(), "missing");
        assertNull(TunerDriverDetector.readV4l2DriverName(missingFile));

        // Passing a directory causes FileReader to throw IOException (simulating unreadable sysfs).
        final File unreadableDir = tempFolder.newFolder("unreadable");
        final String fallbackName = TunerDriverDetector.readV4l2DriverName(unreadableDir);
        assertNull(fallbackName);
        assertEquals(
                TunerDriver.V4L2_QCOM,
                TunerDriverDetector.classifyTunerDriver(fallbackName, true, false)
        );

        final File s610File = tempFolder.newFile("name");
        Files.write(s610File.toPath(), "s610\n".getBytes(StandardCharsets.UTF_8));
        assertEquals("s610", TunerDriverDetector.readV4l2DriverName(s610File));
    }

    @Test
    public void mapsNativeHandshakeBackendToken() {
        assertEquals(TunerDriver.V4L2_QCOM, TunerDriverDetector.fromNativeBackend("v4l2_qcom"));
        assertEquals(TunerDriver.V4L2_RTC6226, TunerDriverDetector.fromNativeBackend("v4l2_rtc6226"));
        assertEquals(TunerDriver.V4L2_EXYNOS, TunerDriverDetector.fromNativeBackend("v4l2_exynos"));
        assertEquals(TunerDriver.HAL_HELIUM, TunerDriverDetector.fromNativeBackend("hal_helium"));
        assertNull(TunerDriverDetector.fromNativeBackend("none"));
        assertNull(TunerDriverDetector.fromNativeBackend(null));
        assertNull(TunerDriverDetector.fromNativeBackend(""));
        assertNull(TunerDriverDetector.fromNativeBackend("unknown"));
    }

    @Test
    public void resolvesNativeBackendFromProvisionalGuess() {
        assertEquals(
                TunerDriver.HAL_HELIUM,
                TunerDriverDetector.resolveNativeBackend(TunerDriver.V4L2_QCOM, "hal_helium")
        );
        assertEquals(
                TunerDriver.V4L2_QCOM,
                TunerDriverDetector.resolveNativeBackend(TunerDriver.HAL_HELIUM, "v4l2_qcom")
        );
        assertEquals(
                TunerDriver.V4L2_QCOM,
                TunerDriverDetector.resolveNativeBackend(TunerDriver.V4L2_QCOM, null)
        );
        assertEquals(
                TunerDriver.V4L2_QCOM,
                TunerDriverDetector.resolveNativeBackend(TunerDriver.V4L2_QCOM, "")
        );
        assertEquals(
                TunerDriver.V4L2_QCOM,
                TunerDriverDetector.resolveNativeBackend(TunerDriver.V4L2_QCOM, "unknown_backend")
        );
        assertEquals(
                TunerDriver.NONE,
                TunerDriverDetector.resolveNativeBackend(TunerDriver.V4L2_QCOM, "none")
        );
        assertEquals(
                TunerDriver.NONE,
                TunerDriverDetector.resolveNativeBackend(null, null)
        );
    }
}
