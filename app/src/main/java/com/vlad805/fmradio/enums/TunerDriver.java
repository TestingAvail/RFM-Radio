package com.vlad805.fmradio.enums;

import com.vlad805.fmradio.preferences.BandUtils;

public enum TunerDriver {
    V4L2_QCOM(true, true, true, true, true, true, 95000, false),
    V4L2_RTC6226(true, false, true, true, true, true, 95000, true),
    V4L2_EXYNOS(false, false, false, false, false, false, 90000, false),
    HAL_HELIUM(true, true, true, true, true, true, 95000, false),
    NONE(false, false, false, false, false, false, 95000, false);

    private final boolean mSupportsSoftMute;
    private final boolean mSupportsNotchFilter;
    private final boolean mSupportsAntenna;
    private final boolean mSupportsAutoAf;
    private final boolean mSupportsJapanWide;
    private final boolean mSupportsStereoDetection;
    private final int mJapanStandardUpperKhz;
    private final boolean mSupportsOirtBand;

    TunerDriver(
            final boolean supportsSoftMute,
            final boolean supportsNotchFilter,
            final boolean supportsAntenna,
            final boolean supportsAutoAf,
            final boolean supportsJapanWide,
            final boolean supportsStereoDetection,
            final int japanStandardUpperKhz,
            final boolean supportsOirtBand
    ) {
        mSupportsSoftMute = supportsSoftMute;
        mSupportsNotchFilter = supportsNotchFilter;
        mSupportsAntenna = supportsAntenna;
        mSupportsAutoAf = supportsAutoAf;
        mSupportsJapanWide = supportsJapanWide;
        mSupportsStereoDetection = supportsStereoDetection;
        mJapanStandardUpperKhz = japanStandardUpperKhz;
        mSupportsOirtBand = supportsOirtBand;
    }

    /**
     * Returns true when this enum represents a concrete detected backend whose
     * capability flags are known. Callers should guard UI feature disabling and
     * band narrowing with this check so an unresolved cold-start {@link #NONE}
     * state does not prematurely hide or disable Qualcomm features.
     */
    public boolean hasKnownCapabilities() {
        return this != NONE;
    }

    public boolean supportsSoftMute() {
        return mSupportsSoftMute;
    }

    public boolean supportsNotchFilter() {
        return mSupportsNotchFilter;
    }

    public boolean supportsAntenna() {
        return mSupportsAntenna;
    }

    public boolean supportsAutoAf() {
        return mSupportsAutoAf;
    }

    public boolean supportsJapanWide() {
        return mSupportsJapanWide;
    }

    public boolean supportsStereoDetection() {
        return mSupportsStereoDetection;
    }

    public int getJapanStandardUpperKhz() {
        return mJapanStandardUpperKhz;
    }

    public boolean supportsOirtBand() {
        return hasKnownCapabilities() && mSupportsOirtBand;
    }

    /** Returns the region preference values accepted by this concrete backend. */
    public int[] getSupportedBands() {
        if (this == V4L2_RTC6226) {
            return new int[]{
                    BandUtils.BAND_EUROPE,
                    BandUtils.BAND_JAPAN_WIDE,
                    BandUtils.BAND_OIRT
            };
        }
        if (this == V4L2_EXYNOS) {
            return new int[]{
                    BandUtils.BAND_EUROPE,
                    BandUtils.BAND_JAPAN_STANDARD,
                    BandUtils.BAND_US
            };
        }
        return new int[]{
                BandUtils.BAND_EUROPE,
                BandUtils.BAND_JAPAN_STANDARD,
                BandUtils.BAND_JAPAN_WIDE,
                BandUtils.BAND_US
        };
    }

    public boolean supportsBand(final int band) {
        for (final int supportedBand : getSupportedBands()) {
            if (supportedBand == band) {
                return true;
            }
        }
        return false;
    }
}
