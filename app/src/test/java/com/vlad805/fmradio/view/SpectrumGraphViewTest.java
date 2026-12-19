package com.vlad805.fmradio.view;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class SpectrumGraphViewTest {
    @Test
    public void snapsFrequenciesWithinBandBounds() {
        assertEquals(87_500, SpectrumGraphView.snapFrequencyKhz(87_400, 87_500, 108_000, 100));
        assertEquals(108_000, SpectrumGraphView.snapFrequencyKhz(108_200, 87_500, 108_000, 100));
        assertEquals(102_800, SpectrumGraphView.snapFrequencyKhz(102_830, 87_500, 108_000, 100));
        assertEquals(102_850, SpectrumGraphView.snapFrequencyKhz(102_830, 87_500, 108_000, 50));
        assertEquals(87_700, SpectrumGraphView.snapFrequencyKhz(87_680, 87_500, 108_000, 200));
    }

    @Test
    public void zoomedViewportKeepsFocalFrequencyAndClampsToBand() {
        // Zoom 2x around midpoint (0.5): 87500..108000 (span 20500) -> span 10250 centered at 97750.
        final float[] mid = SpectrumGraphView.computeZoomedViewport(
                87_500f, 108_000f, 87_500f, 108_000f, 2f, 0.5f
        );
        assertEquals(2f, mid[0], 0.001f);
        assertEquals(92_625f, mid[1], 0.1f);
        assertEquals(102_875f, mid[2], 0.1f);

        // Zoom clamped to MAX_ZOOM and lower band edge.
        final float[] clampedLeft = SpectrumGraphView.computeZoomedViewport(
                87_500f, 108_000f, 87_500f, 108_000f, 99f, 0f
        );
        assertEquals(SpectrumGraphView.MAX_ZOOM, clampedLeft[0], 0.001f);
        assertEquals(87_500f, clampedLeft[1], 0.1f);
        assertEquals(89_550f, clampedLeft[2], 0.1f);

        // Zoom out to 1x restores full band.
        final float[] reset = SpectrumGraphView.computeZoomedViewport(
                92_625f, 102_875f, 87_500f, 108_000f, 0.5f, 0.5f
        );
        assertEquals(1f, reset[0], 0.001f);
        assertEquals(87_500f, reset[1], 0.1f);
        assertEquals(108_000f, reset[2], 0.1f);
    }
}
