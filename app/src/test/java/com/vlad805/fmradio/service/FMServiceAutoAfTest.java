package com.vlad805.fmradio.service;

import com.vlad805.fmradio.controller.TunerStatus;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class FMServiceAutoAfTest {
    @Test
    public void keepsAutoAfOffWhenMainSettingIsDisabled() {
        assertFalse(FMService.resolveEffectiveAutoAf(false, false, false));
        assertFalse(FMService.resolveEffectiveAutoAf(false, false, true));
        assertFalse(FMService.resolveEffectiveAutoAf(false, true, false));
        assertFalse(FMService.resolveEffectiveAutoAf(false, true, true));
    }

    @Test
    public void suppressesAutoAfOnlyWhileRecordingAndSuppressionEnabled() {
        assertTrue(FMService.resolveEffectiveAutoAf(true, false, true));
        assertTrue(FMService.resolveEffectiveAutoAf(true, false, false));
        assertTrue(FMService.resolveEffectiveAutoAf(true, true, false));
        assertFalse(FMService.resolveEffectiveAutoAf(true, true, true));
    }

    @Test
    public void stopsSessionOnUnexpectedNativeDisabledOnlyWhenEnabledAndActive() {
        assertTrue(FMService.shouldStopSessionOnNativeDisabled(false, true, TunerStatus.ENABLED));
        // Ignore rollback during ENABLING, graceful stop (session inactive / IDLE), or destroyed service.
        assertFalse(FMService.shouldStopSessionOnNativeDisabled(false, true, TunerStatus.ENABLING));
        assertFalse(FMService.shouldStopSessionOnNativeDisabled(false, true, TunerStatus.LAUNCHING));
        assertFalse(FMService.shouldStopSessionOnNativeDisabled(false, true, TunerStatus.IDLE));
        assertFalse(FMService.shouldStopSessionOnNativeDisabled(false, false, TunerStatus.ENABLED));
        assertFalse(FMService.shouldStopSessionOnNativeDisabled(true, true, TunerStatus.ENABLED));
    }
}
