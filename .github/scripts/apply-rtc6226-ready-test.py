#!/usr/bin/env python3
"""Apply one RTC6226 RADIO_READY workaround for an isolated test build."""
from pathlib import Path
import sys

if len(sys.argv) != 2 or sys.argv[1] not in {"skip-ready", "g-tuner"}:
    raise SystemExit("usage: apply-rtc6226-ready-test.py skip-ready|g-tuner")

path = Path("native/backend/v4l2_qcom/v4l2_qcom_backend.cpp")
source = path.read_text()

old = """    if (direct_v4l2_transport_) {
        int ready_attempt = 0;

        while (!power_on_completed_ && ready_attempt < kDirectReadyWaitMaxAttempts) {
            sleep_us(10000);
            ++ready_attempt;
        }

        if (!power_on_completed_) {
            log("setup", "RADIO_READY timeout mode=direct attempts=%d state=%d", ready_attempt, fm_storage_.state);
            clear_direct_init_marker();
            return FM_CMD_FAILURE;
        }
    } else {"""

if sys.argv[1] == "skip-ready":
    rtc_branch = """    if (rtc6226_device_) {
        // Test variant A: RTC6226 may not emit the Qualcomm RADIO_READY event.
        log("setup", "RTC6226 test: skipping RADIO_READY wait; assuming ready after setup");
        power_on_completed_ = true;
        fm_storage_.state = RX;
    } else if (direct_v4l2_transport_) {"""
else:
    rtc_branch = """    if (rtc6226_device_) {
        // Test variant B: probe G_TUNER for signal, but do not fail setup if
        // signal is absent or the ioctl is unsupported on this kernel.
        struct v4l2_tuner tuner = {};
        tuner.index = 0;
        tuner.type = V4L2_TUNER_RADIO;
        bool signal_detected = false;
        bool tuner_ioctl_ok = false;
        int last_ioctl_errno = 0;

        for (int attempt = 0; attempt < kDirectReadyWaitMaxAttempts; ++attempt) {
            if (v4l2_ioctl(fd_radio_.load(), VIDIOC_G_TUNER, &tuner) == 0) {
                tuner_ioctl_ok = true;
                if (tuner.signal > 0) {
                    signal_detected = true;
                    break;
                }
            } else {
                last_ioctl_errno = errno;
            }
            sleep_us(10000);
        }

        log("setup", "RTC6226 test: G_TUNER ioctl_ok=%d signal=%u detected=%d last_errno=%d; proceeding",
                tuner_ioctl_ok ? 1 : 0,
                tuner.signal,
                signal_detected ? 1 : 0,
                last_ioctl_errno);
        power_on_completed_ = true;
        fm_storage_.state = RX;
    } else if (direct_v4l2_transport_) {"""

if source.count(old) != 1:
    raise SystemExit(f"expected exactly one direct RADIO_READY block, found {source.count(old)}")

path.write_text(source.replace(old, rtc_branch, 1))
print(f"Applied RTC6226 ready test mode: {sys.argv[1]}")
