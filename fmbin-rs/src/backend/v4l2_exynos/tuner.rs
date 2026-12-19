//! Low-level V4L2 tuner operations for [`ExynosCore`] (Samsung Exynos S610).

use std::sync::atomic::{AtomicBool, Ordering};

use crate::backend::v4l2_exynos::protocol;
use crate::backend::v4l2_exynos::state::ExynosCore;
use crate::log_msg;
use crate::protocol::state::{MetricPatch, RadioStatePatch};
use crate::radio::config::StartupRegion;
use crate::radio::region::{FM_EMPHASIS_75_US, get_region_profile};
use crate::sys::v4l2;

pub(super) fn map_region_to_s610_band(region: StartupRegion) -> i32 {
    match region {
        StartupRegion::Japan => protocol::S610_BAND_JAPAN,
        StartupRegion::JapanWide => protocol::S610_BAND_JAPAN_WIDE,
        StartupRegion::Europe | StartupRegion::UnitedStates => protocol::S610_BAND_EU_US,
    }
}

pub(super) fn get_exynos_band_bounds(region: StartupRegion) -> (u32, u32) {
    if region == StartupRegion::Japan {
        // S610 band 1 (Japan) in radio-s610.c is 76000..90000 kHz.
        return (76_000, 90_000);
    }

    let profile = get_region_profile(region);
    (profile.lower_frequency_khz, profile.upper_frequency_khz)
}

fn map_spacing_to_s610(spacing_khz: i32) -> i32 {
    if spacing_khz <= 50 {
        protocol::S610_SPACING_50_KHZ
    } else if spacing_khz <= 100 {
        protocol::S610_SPACING_100_KHZ
    } else {
        protocol::S610_SPACING_200_KHZ
    }
}

fn map_emphasis_to_s610(emphasis: i32) -> i32 {
    if emphasis == FM_EMPHASIS_75_US {
        v4l2::V4L2_DEEMPHASIS_75_US
    } else {
        v4l2::V4L2_DEEMPHASIS_50_US
    }
}

impl ExynosCore {
    /// Opens `/dev/radio0` (idempotent) and logs driver capabilities via `VIDIOC_QUERYCAP`.
    pub(super) fn open_device(&self) -> bool {
        if self.v4l2.fd().is_some() {
            return true;
        }

        if !self.v4l2.open_device("/dev/radio0") {
            return false;
        }

        let Some(fd) = self.v4l2.fd() else {
            return false;
        };

        match self.v4l2.dev.querycap(fd) {
            Ok(cap) => {
                log_msg!(
                    self.log,
                    "init",
                    "driver={} card={} version=0x{:x}",
                    cap.driver_str(),
                    cap.card_str(),
                    cap.version
                );
                true
            }
            Err(err) => {
                log_msg!(
                    self.log,
                    "init",
                    "VIDIOC_QUERYCAP failed, errno={:?} ({err})",
                    err.raw_os_error()
                );
                self.v4l2.close_device();
                false
            }
        }
    }

    pub(super) fn apply_band(&self, region: StartupRegion) -> bool {
        let band = map_region_to_s610_band(region);
        let profile = get_region_profile(region);

        if !self.v4l2.set_ctrl(protocol::S610_CID_CH_BAND, band) {
            return false;
        }

        let deemphasis = map_emphasis_to_s610(profile.emphasis);

        if !self
            .v4l2
            .set_ctrl(protocol::S610_CID_TUNE_DEEMPHASIS, deemphasis)
        {
            log_msg!(self.log, "region", "warning: failed to set deemphasis");
        }

        *self.region.lock().unwrap() = region;
        true
    }

    pub(super) fn apply_spacing(&self, spacing_khz: i32) -> bool {
        let step = map_spacing_to_s610(spacing_khz);

        if !self.v4l2.set_ctrl(protocol::S610_CID_CH_SPACING, step) {
            return false;
        }

        self.spacing_khz
            .store(spacing_khz.max(0) as u32, Ordering::Release);
        true
    }

    /// Writes S610 inverted audio mute (`0 = mute`, `1 = unmute`).
    pub(super) fn apply_mute(&self, mute: bool) -> bool {
        self.v4l2.set_ctrl(
            protocol::S610_CID_AUDIO_MUTE,
            if mute {
                protocol::S610_MUTE_ON
            } else {
                protocol::S610_MUTE_OFF
            },
        )
    }

    /// Clamps and tunes to `frequency_khz` using S610's `kHz * 16000` frequency units,
    /// then reads back the actual settled frequency from the driver.
    pub(super) fn apply_frequency_khz(&self, frequency_khz: u32) -> bool {
        let Some(fd) = self.v4l2.fd() else {
            return false;
        };

        let region = *self.region.lock().unwrap();
        let (lower_khz, upper_khz) = get_exynos_band_bounds(region);
        let clamped = frequency_khz.clamp(lower_khz, upper_khz);

        let freq = v4l2::V4l2Frequency {
            tuner: 0,
            freq_type: v4l2::V4L2_TUNER_RADIO,
            frequency: clamped * protocol::S610_FREQ_MULTIPLIER,
            reserved: [0; 8],
        };

        if let Err(err) = self.v4l2.dev.set_frequency(fd, &freq) {
            log_msg!(
                self.log,
                "tune",
                "VIDIOC_S_FREQUENCY khz={clamped} failed, errno={:?} ({err})",
                err.raw_os_error()
            );
            return false;
        }

        let actual = self.read_frequency_khz().unwrap_or(clamped);
        self.current_frequency_khz.store(actual, Ordering::Release);
        true
    }

    pub(super) fn read_frequency_khz(&self) -> Option<u32> {
        let fd = self.v4l2.fd()?;
        let mut freq = v4l2::V4l2Frequency {
            tuner: 0,
            freq_type: v4l2::V4L2_TUNER_RADIO,
            ..v4l2::V4l2Frequency::default()
        };
        self.v4l2.dev.get_frequency(fd, &mut freq).ok()?;
        Some(freq.frequency / protocol::S610_FREQ_MULTIPLIER)
    }

    /// Reads the configured stereo/mono `audmode` from `VIDIOC_G_TUNER`
    /// (S610 echoes configured mode only; it does not expose live pilot-tone detection).
    pub(super) fn read_stereo(&self) -> Option<bool> {
        let fd = self.v4l2.fd()?;
        let mut tuner = v4l2::V4l2Tuner::default();
        self.v4l2.dev.get_tuner(fd, &mut tuner).ok()?;
        Some(tuner.audmode != v4l2::V4L2_TUNER_MODE_MONO)
    }

    pub(super) fn publish_state(
        &self,
        frequency_khz: Option<i32>,
        stereo: Option<bool>,
        rmssi: MetricPatch,
        sinr: MetricPatch,
    ) {
        let mut patch = RadioStatePatch::empty();
        patch.frequency_khz = frequency_khz;
        patch.stereo = stereo;
        patch.rmssi = rmssi;
        patch.sinr = sinr;
        self.sink.send_radio_state_patch(&patch);
    }

    /// Reads current S610 RSSI (sign-extended low byte) and SNR (clamped to `[-128, 127]`)
    /// and emits a state patch.
    pub(super) fn publish_metrics(&self) -> bool {
        if !self.enabled.load(Ordering::Acquire) || self.is_busy() {
            return false;
        }

        let (raw_rssi, raw_snr, stereo) = {
            let _ioctl = self.ioctl_lock.lock().unwrap();

            if self.v4l2.fd().is_none() {
                return false;
            }

            (
                self.v4l2.get_ctrl(protocol::S610_CID_RSSI_CURR),
                self.v4l2.get_ctrl(protocol::S610_CID_SNR_CURR),
                self.read_stereo(),
            )
        };

        if raw_rssi.is_none() && raw_snr.is_none() && stereo.is_none() {
            return false;
        }

        let rmssi = match raw_rssi {
            Some(v) => MetricPatch::Value((v as u8) as i8 as i32),
            None => MetricPatch::Absent,
        };

        let sinr = match raw_snr {
            Some(v) => MetricPatch::Value(v.clamp(-128, 127)),
            None => MetricPatch::Absent,
        };

        self.publish_state(None, stereo, rmssi, sinr);
        true
    }

    /// Clears `active_flag` on seek/scan exit and flushes any deferred volume change.
    pub(super) fn finish_scan_or_seek_volume_sync(&self, active_flag: &AtomicBool) {
        let needs_sync = {
            let vol = self.volume.lock().unwrap();
            active_flag.store(false, Ordering::Release);
            self.enabled.load(Ordering::Acquire) && vol.applied != Some(vol.desired)
        };

        if needs_sync {
            let _ioctl = self.ioctl_lock.lock().unwrap();
            let mut vol = self.volume.lock().unwrap();
            let should_apply = self.v4l2.fd().is_some()
                && self.enabled.load(Ordering::Acquire)
                && vol.applied != Some(vol.desired);

            if should_apply {
                let target = vol.desired;

                if self.v4l2.set_ctrl(protocol::S610_CID_AUDIO_VOLUME, target) {
                    vol.applied = Some(target);
                }
            }
        }
    }
}
