//! 50 kHz FM band spectrum sweep worker for [`ExynosCore`] (Samsung Exynos S610).

use std::sync::atomic::Ordering;
use std::thread;
use std::time::Duration;

use crate::backend::v4l2_exynos::{ExynosCore, controls, get_exynos_band_bounds};
use crate::log_msg;
use crate::radio::spectrum;

impl ExynosCore {
    pub(crate) fn spectrum_worker(&self) {
        struct RunningGuard<'a>(&'a ExynosCore);
        impl Drop for RunningGuard<'_> {
            fn drop(&mut self) {
                self.0.finish_search_worker();
            }
        }
        let _running_guard = RunningGuard(self);

        let region = *self.region.lock().unwrap();
        let (lower_khz, upper_khz) = get_exynos_band_bounds(region);
        let saved_khz = self.current_frequency_khz.load(Ordering::Acquire);
        let saved_spacing = self.spacing_khz.load(Ordering::Acquire) as i32;
        let freqs =
            spectrum::spectrum_frequencies(lower_khz, upper_khz, spectrum::SPECTRUM_STEP_KHZ);
        let mut cancelled = false;
        let mut spacing_changed = false;

        log_msg!(
            self.log,
            "spectrum",
            "start lower={lower_khz} upper={upper_khz} step={} points={}",
            spectrum::SPECTRUM_STEP_KHZ,
            freqs.len()
        );

        {
            let _ioctl = self.ioctl_lock.lock().unwrap();

            if self.v4l2.fd().is_none() || !self.enabled.load(Ordering::Acquire) {
                cancelled = true;
            } else {
                self.apply_mute(true);

                if saved_spacing != spectrum::SPECTRUM_STEP_KHZ as i32
                    && self.apply_spacing(spectrum::SPECTRUM_STEP_KHZ as i32)
                {
                    spacing_changed = true;
                }
            }
        }

        if !cancelled {
            let mut rmssi_buf = Vec::with_capacity(spectrum::SPECTRUM_SAMPLES_PER_FREQ);
            let mut sinr_buf = Vec::with_capacity(spectrum::SPECTRUM_SAMPLES_PER_FREQ);

            for freq in freqs {
                if self.search_cancel.load(Ordering::Acquire)
                    || !self.enabled.load(Ordering::Acquire)
                {
                    cancelled = true;
                    break;
                }

                let tuned = {
                    let _ioctl = self.ioctl_lock.lock().unwrap();
                    self.tune_frequency_khz(freq)
                };

                if !tuned {
                    continue;
                }

                if self.spectrum_settle_ms > 0 {
                    thread::sleep(Duration::from_millis(self.spectrum_settle_ms));
                }

                rmssi_buf.clear();
                sinr_buf.clear();

                for sample_idx in 0..spectrum::SPECTRUM_SAMPLES_PER_FREQ {
                    if self.search_cancel.load(Ordering::Acquire)
                        || !self.enabled.load(Ordering::Acquire)
                    {
                        cancelled = true;
                        break;
                    }

                    if sample_idx > 0 && self.spectrum_sample_gap_ms > 0 {
                        thread::sleep(Duration::from_millis(self.spectrum_sample_gap_ms));
                    }

                    let (raw_rssi, raw_snr) = {
                        let _ioctl = self.ioctl_lock.lock().unwrap();

                        if self.v4l2.fd().is_none() {
                            (None, None)
                        } else {
                            (
                                self.v4l2.get_ctrl(controls::S610_CID_RSSI_CURR),
                                self.v4l2.get_ctrl(controls::S610_CID_SNR_CURR),
                            )
                        }
                    };

                    if let Some(v) = raw_rssi {
                        rmssi_buf.push((v as u8) as i8 as i32);
                    }

                    if let Some(v) = raw_snr {
                        sinr_buf.push(v.clamp(-128, 127));
                    }
                }

                if cancelled {
                    break;
                }

                let rmssi = spectrum::median_i32(&mut rmssi_buf);
                let sinr = spectrum::median_i32(&mut sinr_buf);

                if rmssi.is_some() || sinr.is_some() {
                    self.sink.send_spectrum_point(freq as i32, rmssi, sinr);
                }
            }
        }

        // Restore spacing, original station frequency, volume, and unmute.
        {
            let _ioctl = self.ioctl_lock.lock().unwrap();

            if self.v4l2.fd().is_some() {
                if spacing_changed {
                    self.apply_spacing(saved_spacing);
                }

                self.reset_rds_state();

                if self.enabled.load(Ordering::Acquire) {
                    let _ = self.tune_frequency_khz(saved_khz);
                    self.rds_generation.fetch_add(1, Ordering::AcqRel);
                    {
                        let mut vol = self.volume.lock().unwrap();
                        let target = vol.desired;

                        if self.v4l2.set_ctrl(controls::S610_CID_AUDIO_VOLUME, target) {
                            vol.applied = Some(target);
                        }
                    }
                    self.apply_mute(false);
                }
            }
        }

        log_msg!(self.log, "spectrum", "done cancelled={cancelled}");

        if self.enabled.load(Ordering::Acquire) {
            self.sink.send_spectrum_done(cancelled);
        }

        self.finish_scan_or_seek_volume_sync(&self.spectrum_active);
    }
}
