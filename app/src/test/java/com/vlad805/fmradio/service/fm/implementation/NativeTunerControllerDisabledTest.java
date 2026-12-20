package com.vlad805.fmradio.service.fm.implementation;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class NativeTunerControllerDisabledTest {
    @Test
    public void forwardsUnexpectedNativeDisabledOnlyForActiveNonDisabledSession() {
        assertTrue(NativeTunerController.shouldForwardNativeDisabled(true, false));
        assertFalse(NativeTunerController.shouldForwardNativeDisabled(true, true));
        assertFalse(NativeTunerController.shouldForwardNativeDisabled(false, false));
        assertFalse(NativeTunerController.shouldForwardNativeDisabled(false, true));
    }
}
