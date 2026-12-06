package com.vlad805.fmradio.preferences;

import com.vlad805.fmradio.enums.TunerDriver;

/**
 * vlad805 (c) 2021
 */
public class BandUtils {
    public static class BandLimit {
        public final int lower;
        public final int upper;

        public BandLimit(final int lower, final int upper) {
            this.lower = lower;
            this.upper = upper;
        }
    }

    public static final int BAND_EUROPE = 1;
    public static final int BAND_JAPAN_STANDARD = 2;
    public static final int BAND_JAPAN_WIDE = 3;
    public static final int BAND_US = 4;
    public static final int BAND_OIRT = 5;

    public static final int SPACING_50kHz = 1;
    public static final int SPACING_100kHz = 2;
    public static final int SPACING_200kHz = 3;

    private static final BandLimit LIMIT_EU = new BandLimit(87500, 108000);
    private static final BandLimit LIMIT_JP_STD = new BandLimit(76000, 95000);
    private static final BandLimit LIMIT_JP_STD_NARROW = new BandLimit(76000, 90000);
    private static final BandLimit LIMIT_JP_WIDE = new BandLimit(76000, 108000);
    private static final BandLimit LIMIT_OIRT = new BandLimit(65900, 74000);

    public static BandLimit getBandLimit(final int type) {
        return getBandLimit(type, null);
    }

    public static BandLimit getBandLimit(final int type, final TunerDriver driver) {
        final boolean hasDriver = driver != null && driver.hasKnownCapabilities();
        if (type == BAND_OIRT) {
            return hasDriver && driver.supportsOirtBand() ? LIMIT_OIRT : LIMIT_EU;
        }
        if (hasDriver && !driver.supportsJapanWide() && (type == BAND_JAPAN_STANDARD || type == BAND_JAPAN_WIDE)) {
            return japanStandardLimitFor(driver);
        }
        switch (type) {
            case BAND_JAPAN_STANDARD: {
                return hasDriver ? japanStandardLimitFor(driver) : LIMIT_JP_STD;
            }

            case BAND_JAPAN_WIDE: {
                return LIMIT_JP_WIDE;
            }

            case BAND_EUROPE:
            case BAND_US:
            default: {
                return LIMIT_EU;
            }
        }
    }

    public static int getSupportedBand(final int type, final TunerDriver driver) {
        if (type == BAND_OIRT && (driver == null || !driver.supportsOirtBand())) {
            return BAND_EUROPE;
        }
        if (type == BAND_JAPAN_WIDE && driver != null && driver.hasKnownCapabilities() && !driver.supportsJapanWide()) {
            return BAND_JAPAN_STANDARD;
        }
        if (driver != null && driver.hasKnownCapabilities() && !driver.supportsBand(type)) {
            return BAND_EUROPE;
        }
        return type;
    }

    private static BandLimit japanStandardLimitFor(final TunerDriver driver) {
        final int upperKhz = driver.getJapanStandardUpperKhz();
        if (upperKhz == LIMIT_JP_STD.upper) {
            return LIMIT_JP_STD;
        }
        if (upperKhz == LIMIT_JP_STD_NARROW.upper) {
            return LIMIT_JP_STD_NARROW;
        }
        return new BandLimit(LIMIT_JP_STD.lower, upperKhz);
    }

    /** Returns the actual channel raster, including the fixed historical OIRT grid. */
    public static int getChannelSpacing(final int region, final int spacingPreference) {
        return region == BAND_OIRT ? 30 : getSpacing(spacingPreference);
    }

    /** OIRT channel centres are 65.900 MHz + N * 30 kHz. */
    public static int snapOirtFrequency(final int frequencyKhz) {
        final int first = 65900;
        final int last = 74000;
        final int clamped = Math.max(first, Math.min(last, frequencyKhz));
        final int index = (clamped - first + 15) / 30;
        return Math.min(last, first + index * 30);
    }

    public static int getSpacing(final int type) {
        switch (type) {
            case SPACING_50kHz: return 50;
            case SPACING_200kHz: return 200;
            case SPACING_100kHz: default: return 100;
        }
    }
}
