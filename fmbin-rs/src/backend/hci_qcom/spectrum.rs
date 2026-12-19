//! 50 kHz FM band spectrum sweep worker for [`HciCore`] (Qualcomm Helium FM HCI).

use std::sync::Arc;
use std::sync::atomic::Ordering;
use std::thread;
use std::time::Duration;

use crate::backend::hci_qcom::protocol;
use crate::backend::hci_qcom::state::{CMD_TIMEOUT_MS, HciCore};
use crate::log_msg;
use crate::radio::rmssi::decode_rmssi;
use crate::radio::spectrum::{
    SPECTRUM_SAMPLES_PER_FREQ, SPECTRUM_STEP_KHZ, median_i32, spectrum_frequencies,
};

impl HciCore {
    pub(super) fn stop_spectrum_thread(&self) {
        {
            let mut s = self.state.lock().unwrap();
            s.spectrum_cancel = true;
        }
        self.event_cond.notify_all();

        if let Some(handle) = self.spectrum_thread.lock().unwrap().take() {
            let _ = handle.join();
        }
    }

    fn spectrum_tune_and_wait(&self, freq_khz: i32) -> (bool, Option<i32>, Option<i32>) {
        {
            let mut s = self.state.lock().unwrap();

            if s.spectrum_cancel || !s.enabled {
                return (false, None, None);
            }

            s.spectrum_tune_target_khz = Some(freq_khz);
            s.spectrum_tune_failed = false;
            s.spectrum_tune_rssi = None;
            s.spectrum_tune_sinr = None;
        }

        if self
            .send_cmd_raw(protocol::HCI_OP_TUNE_STATION, &freq_khz.to_le_bytes())
            .is_err()
        {
            let mut s = self.state.lock().unwrap();
            s.spectrum_tune_target_khz = None;
            return (false, None, None);
        }

        let guard = self.state.lock().unwrap();
        let (mut s, _) = self
            .event_cond
            .wait_timeout_while(
                guard,
                Duration::from_millis(self.scan_tune_timeout_ms),
                |st| {
                    st.enabled
                        && !st.spectrum_cancel
                        && st.spectrum_tune_target_khz.is_some()
                        && !st.spectrum_tune_failed
                },
            )
            .unwrap();

        let ok = s.enabled
            && !s.spectrum_cancel
            && s.spectrum_tune_target_khz.is_none()
            && !s.spectrum_tune_failed;
        let rssi = s.spectrum_tune_rssi;
        let sinr = s.spectrum_tune_sinr;
        s.spectrum_tune_target_khz = None;
        s.spectrum_tune_failed = false;
        (ok, rssi, sinr)
    }

    pub(super) fn spectrum_worker(
        self: &Arc<Self>,
        saved_freq_khz: u32,
        saved_spacing_khz: i32,
        lower_khz: u32,
        upper_khz: u32,
    ) {
        let freqs = spectrum_frequencies(lower_khz, upper_khz, SPECTRUM_STEP_KHZ);
        let settle_ms = self.spectrum_settle_ms.load(Ordering::Acquire);
        let sample_gap_ms = self.spectrum_sample_gap_ms.load(Ordering::Acquire);

        log_msg!(
            self.log,
            "spectrum",
            "sweep start lower_khz={lower_khz} upper_khz={upper_khz} points={} saved_khz={saved_freq_khz}",
            freqs.len()
        );

        self.apply_mute(true);

        let spacing_changed = if saved_spacing_khz != 50 {
            {
                let mut s = self.state.lock().unwrap();
                s.spacing_khz = 50;
            }
            self.apply_recv_conf().is_ok()
        } else {
            false
        };

        let mut cancelled = false;

        for freq in freqs {
            {
                let s = self.state.lock().unwrap();

                if s.spectrum_cancel || !s.enabled {
                    cancelled = true;
                    break;
                }
            }

            let (tuned, tune_rssi, tune_sinr) = self.spectrum_tune_and_wait(freq as i32);

            {
                let s = self.state.lock().unwrap();

                if s.spectrum_cancel || !s.enabled {
                    cancelled = true;
                    break;
                }
            }

            if !tuned {
                continue;
            }

            if settle_ms > 0 {
                thread::sleep(Duration::from_millis(settle_ms));
            }

            let mut rmssi_samples = Vec::with_capacity(SPECTRUM_SAMPLES_PER_FREQ);
            let mut sinr_samples = Vec::with_capacity(SPECTRUM_SAMPLES_PER_FREQ);

            // Helium firmware only emits EV_TUNE_STATUS after PLL lock + AGC settle (~100 ms)
            // and includes fresh RSSI/SINR in the event, so use it as sample #1 and collect the
            // remaining samples via GET_STATION_PARAM (~14 ms UART round-trip each).
            if let Some(r) = tune_rssi {
                rmssi_samples.push(r);
            }

            if let Some(sn) = tune_sinr {
                sinr_samples.push(sn);
            }

            let extra_samples = if tune_rssi.is_some() || tune_sinr.is_some() {
                SPECTRUM_SAMPLES_PER_FREQ.saturating_sub(1)
            } else {
                SPECTRUM_SAMPLES_PER_FREQ
            };

            for sample_idx in 0..extra_samples {
                {
                    let s = self.state.lock().unwrap();

                    if s.spectrum_cancel || !s.enabled {
                        cancelled = true;
                        break;
                    }
                }

                if let Some((protocol::FM_HC_STATUS_SUCCESS, rsp)) =
                    self.send_cmd_sync(protocol::HCI_OP_GET_STATION_PARAM, &[], CMD_TIMEOUT_MS)
                    && rsp.len() >= 11
                {
                    rmssi_samples.push(decode_rmssi(rsp[5] as i32));
                    sinr_samples.push((rsp[9] as i8) as i32);
                }

                if sample_idx + 1 < extra_samples && sample_gap_ms > 0 {
                    thread::sleep(Duration::from_millis(sample_gap_ms));
                }
            }

            if cancelled {
                break;
            }

            let rmssi = median_i32(&mut rmssi_samples).or(tune_rssi);
            let sinr = median_i32(&mut sinr_samples).or(tune_sinr);
            self.sink.send_spectrum_point(freq as i32, rmssi, sinr);
        }

        let still_enabled = self.state.lock().unwrap().enabled;

        if still_enabled {
            if spacing_changed {
                {
                    let mut s = self.state.lock().unwrap();
                    s.spacing_khz = saved_spacing_khz;
                }
                let _ = self.apply_recv_conf();
            }

            if saved_freq_khz > 0 {
                // Temporarily allow the restore tune to complete even if the sweep was cancelled.
                {
                    let mut s = self.state.lock().unwrap();
                    s.spectrum_cancel = false;
                }
                let _ = self.spectrum_tune_and_wait(saved_freq_khz as i32);
            }

            self.apply_mute(false);
        }

        {
            let mut s = self.state.lock().unwrap();
            s.spectrum_active = false;
            s.spectrum_cancel = false;
            s.spectrum_tune_target_khz = None;
            s.spectrum_tune_failed = false;
        }
        self.event_cond.notify_all();
        log_msg!(
            self.log,
            "spectrum",
            "sweep done cancelled={}",
            i32::from(cancelled)
        );
        self.sink.send_spectrum_done(cancelled);
    }
}
