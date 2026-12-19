//! Seek and bounded full-band scan workers for [`ExynosCore`] (Samsung Exynos S610).

use std::sync::Arc;
use std::sync::atomic::Ordering;
use std::thread;
use std::time::Duration;

use crate::backend::v4l2_exynos::protocol;
use crate::backend::v4l2_exynos::state::ExynosCore;
use crate::backend::v4l2_exynos::tuner::get_exynos_band_bounds;
use crate::log_msg;
use crate::protocol::state::MetricPatch;
use crate::radio::scan::{ScanAddResult, ScanResultCollector};
use crate::sys::v4l2;

const SEEK_EAGAIN_MAX_RETRIES: usize = 2;
const SEEK_EAGAIN_RETRY_MS: u64 = 20;

/// Exclusive background worker kinds sharing [`ExynosCore::search_thread`].
pub(super) enum WorkerKind {
    Seek(i32),
    Search,
    Spectrum,
}

/// Ensures [`ExynosCore::finish_search_worker`] runs on every exit path of a spawned worker.
struct SearchWorkerGuard<'a>(&'a ExynosCore);

impl Drop for SearchWorkerGuard<'_> {
    fn drop(&mut self) {
        self.0.finish_search_worker();
    }
}

impl ExynosCore {
    /// Stops any finished prior worker, marks `kind` active, and spawns its background thread
    /// wrapped in [`SearchWorkerGuard`]. Caller is responsible for operation-specific
    /// preconditions (`enabled` / open `fd`) before calling.
    pub(super) fn start_worker(self: &Arc<Self>, kind: WorkerKind) -> bool {
        if self.is_busy() || self.is_search_worker_running() {
            return false;
        }

        if !self.stop_search_thread() {
            return false;
        }

        let (thread_name, active_flag) = match kind {
            WorkerKind::Seek(_) => ("fm-s610-seek", &self.seek_active),
            WorkerKind::Search => ("fm-s610-scan", &self.search_active),
            WorkerKind::Spectrum => ("fm-s610-spectrum", &self.spectrum_active),
        };

        self.search_cancel.store(false, Ordering::Release);
        active_flag.store(true, Ordering::Release);
        *self.search_thread_running.lock().unwrap() = true;

        let core = Arc::clone(self);
        let spawned = thread::Builder::new()
            .name(thread_name.into())
            .spawn(move || {
                let _running_guard = SearchWorkerGuard(&core);

                match kind {
                    WorkerKind::Seek(direction) => core.seek_worker(direction),
                    WorkerKind::Search => core.search_worker(),
                    WorkerKind::Spectrum => core.spectrum_worker(),
                }
            });

        match spawned {
            Ok(handle) => {
                *self.search_thread.lock().unwrap() = Some(handle);
                true
            }
            Err(_) => {
                active_flag.store(false, Ordering::Release);
                self.finish_search_worker();
                false
            }
        }
    }

    pub(super) fn finish_search_worker(&self) {
        *self.search_thread_running.lock().unwrap() = false;
        self.search_thread_cond.notify_all();
    }

    /// Signals cancellation (`S610_CID_SEEK_CANCEL`) and waits up to `search_stop_timeout_ms`
    /// for any running seek/scan/spectrum worker to exit cleanly.
    pub(super) fn stop_search_thread(&self) -> bool {
        self.search_cancel.store(true, Ordering::Release);

        let hw_seek_in_progress =
            self.search_active.load(Ordering::Acquire) || self.seek_active.load(Ordering::Acquire);

        if hw_seek_in_progress && self.v4l2.fd().is_some() {
            self.v4l2.set_ctrl(protocol::S610_CID_SEEK_CANCEL, 1);
        }

        let handle = self.search_thread.lock().unwrap().take();

        if handle.is_some() || self.is_search_worker_running() {
            let guard = self.search_thread_running.lock().unwrap();
            let (running, _) = self
                .search_thread_cond
                .wait_timeout_while(
                    guard,
                    Duration::from_millis(self.search_stop_timeout_ms),
                    |is_running| *is_running,
                )
                .unwrap();

            if *running {
                log_msg!(
                    self.log,
                    "search",
                    "search worker did not exit within {} ms teardown bound",
                    self.search_stop_timeout_ms
                );
                // Detach handle without blocking forever; `search_thread_running` stays true
                // so callers will not close `fd` or spawn an overlapping worker while the
                // kernel ioctl is still in flight.
                drop(handle);
                return false;
            }
        }

        if let Some(join_handle) = handle {
            let _ = join_handle.join();
        }

        self.search_active.store(false, Ordering::Release);
        self.seek_active.store(false, Ordering::Release);
        true
    }

    /// Runs a single blocking `VIDIOC_S_HW_FREQ_SEEK` with `O_NONBLOCK` temporarily cleared
    /// (S610 returns `-EAGAIN` when `O_NONBLOCK` is set on the fd).
    fn start_hw_seek(&self, upward: bool, wrap_around: bool) -> Result<(), i32> {
        let Some(fd) = self.v4l2.fd() else {
            return Err(libc::EBADF);
        };

        // s610_radio_s_hw_freq_seek returns -EAGAIN if O_NONBLOCK is set on fd.
        // Fail fast if we cannot inspect or temporarily clear O_NONBLOCK instead of
        // silently letting VIDIOC_S_HW_FREQ_SEEK fail with EAGAIN.
        let orig_flags = self.v4l2.dev.get_fd_flags(fd).map_err(|err| {
            let code = err.raw_os_error().unwrap_or(libc::EIO);
            log_msg!(
                self.log,
                "seek",
                "F_GETFL failed before hw seek, errno={code} ({err})"
            );
            code
        })?;
        let was_nonblock = (orig_flags & libc::O_NONBLOCK) != 0;

        if was_nonblock {
            self.v4l2
                .dev
                .set_fd_flags(fd, orig_flags & !libc::O_NONBLOCK)
                .map_err(|err| {
                    let code = err.raw_os_error().unwrap_or(libc::EIO);
                    log_msg!(
                        self.log,
                        "seek",
                        "failed to clear O_NONBLOCK before hw seek, errno={code} ({err})"
                    );
                    code
                })?;
        }

        // Stock-HAL ritual before each seek: maps 4 -> FM_TUNER_AUTONOMOUS_SEARCH_MODE_NEXT.
        self.v4l2
            .set_ctrl(protocol::S610_CID_SEEK_MODE, protocol::S610_SEEK_MODE_NEXT);

        let hw_seek = v4l2::V4l2HwFreqSeek {
            tuner: 0,
            seek_type: v4l2::V4L2_TUNER_RADIO,
            seek_upward: u32::from(upward),
            wrap_around: u32::from(wrap_around),
            spacing: self.spacing_khz.load(Ordering::Acquire) * 1000,
            ..v4l2::V4l2HwFreqSeek::default()
        };
        let res = self.v4l2.dev.hw_freq_seek(fd, &hw_seek);

        let restore_err = if was_nonblock {
            self.v4l2.dev.set_fd_flags(fd, orig_flags).err().map(|err| {
                let code = err.raw_os_error().unwrap_or(libc::EIO);
                log_msg!(
                    self.log,
                    "seek",
                    "failed to restore O_NONBLOCK after hw seek, errno={code} ({err})"
                );
                code
            })
        } else {
            None
        };

        match res {
            Ok(()) => {
                if let Some(code) = restore_err {
                    Err(code)
                } else {
                    Ok(())
                }
            }
            Err(err) => {
                let code = err.raw_os_error().unwrap_or(libc::EIO);
                log_msg!(
                    self.log,
                    "seek",
                    "VIDIOC_S_HW_FREQ_SEEK upward={} wrap={} failed, errno={code} ({err})",
                    i32::from(upward),
                    i32::from(wrap_around)
                );
                Err(code)
            }
        }
    }

    fn seek_worker(&self, direction: i32) {
        let mut found_khz: Option<u32> = None;
        let mut cancelled = false;

        {
            let _ioctl = self.ioctl_lock.lock().unwrap();
            let can_seek = self.v4l2.fd().is_some()
                && self.enabled.load(Ordering::Acquire)
                && !self.search_cancel.load(Ordering::Acquire);

            if can_seek {
                self.apply_mute(true);
                self.reset_rds_state();
                let seek_ok = self.start_hw_seek(direction >= 0, true).is_ok();
                cancelled = self.search_cancel.load(Ordering::Acquire)
                    || !self.enabled.load(Ordering::Acquire);

                if seek_ok && !cancelled {
                    found_khz = self.read_frequency_khz();

                    if let Some(khz) = found_khz {
                        self.current_frequency_khz.store(khz, Ordering::Release);
                    } else {
                        log_msg!(
                            self.log,
                            "seek",
                            "failed to read frequency after hw seek; suppressing seek_done"
                        );
                    }
                }

                self.rds_generation.fetch_add(1, Ordering::AcqRel);
                {
                    let mut vol = self.volume.lock().unwrap();
                    let target = vol.desired;

                    if self.v4l2.set_ctrl(protocol::S610_CID_AUDIO_VOLUME, target) {
                        vol.applied = Some(target);
                    }
                }
                self.apply_mute(false);
            }
        }

        let emit_done = found_khz.is_some() && !cancelled && self.enabled.load(Ordering::Acquire);

        if let Some(khz) = found_khz.filter(|_| emit_done) {
            self.publish_state(
                Some(khz as i32),
                None,
                MetricPatch::Absent,
                MetricPatch::Absent,
            );
            self.sink.send_native_event("seek_done");
        }

        self.finish_scan_or_seek_volume_sync(&self.seek_active);

        if emit_done {
            let _ = self.publish_metrics();
        }
    }

    fn search_worker(&self) {
        let mut collector = ScanResultCollector::new();
        let region = *self.region.lock().unwrap();
        let (lower_khz, upper_khz) = get_exynos_band_bounds(region);
        let saved_khz = self.current_frequency_khz.load(Ordering::Acquire);
        let mut scan_failed = false;
        let mut cancelled = false;
        let mut publish_restored_state = false;
        let mut restored_khz = saved_khz;

        {
            let _ioctl = self.ioctl_lock.lock().unwrap();

            if self.v4l2.fd().is_none() {
                scan_failed = true;
            } else {
                self.apply_mute(true);

                // Samsung S610 kernel workaround for the lower band edge (e.g. 87.5 MHz):
                // `fm_rx_seek()` in `radio-s610.c` hardcodes `FM_TUNER_AUTONOMOUS_SEARCH_MODE_NEXT`,
                // which always steps `freq += spacing` *before* checking the channel. As a result,
                // both an upward scan from `lower_khz` and an upward wrap from `upper_khz` jump
                // straight to `lower_khz + spacing` and skip `lower_khz` (even Samsung's stock app
                // misses 87.5 MHz).
                //
                // To check `lower_khz` with the exact hardware RSSI/IF_COUNT detector, tune one
                // spacing step above it (`lower_khz + spacing`) and run a single non-wrapping
                // downward seek (`upward=false, wrap_around=false`):
                // - `fm_tuner_push_freq(down=true)` lands on `lower_khz`, where `fm_band_trim()`
                //   (`<= band_limit_lo`) immediately flags `hit_band_limit = true`.
                // - If a station is present at `lower_khz`, `hw_freq_seek` returns `Ok(())` at
                //   `lower_khz` and we record it.
                // - If no station is present, `wrap_around=false` stops immediately at `lower_khz`
                //   with `FLAG_BD_LMT` (`EINVAL` / errno 22) without scanning further down; that
                //   error is expected and ignored, and the normal upward scan proceeds from
                //   `lower_khz` to `upper_khz`.
                let probe_khz = lower_khz + self.spacing_khz.load(Ordering::Acquire).max(50);

                if probe_khz <= upper_khz
                    && self.apply_frequency_khz(probe_khz)
                    && self.start_hw_seek(false, false).is_ok()
                    && self.read_frequency_khz() == Some(lower_khz)
                    && collector.add(lower_khz as i32) == ScanAddResult::Added
                {
                    self.sink.send_search_progress(collector.count());
                }

                if self.search_cancel.load(Ordering::Acquire)
                    || !self.enabled.load(Ordering::Acquire)
                {
                    cancelled = true;
                } else if !self.apply_frequency_khz(lower_khz) {
                    log_msg!(
                        self.log,
                        "search",
                        "failed to tune to lower band edge {lower_khz}"
                    );
                    scan_failed = true;
                } else {
                    let mut prev_khz = lower_khz;
                    let mut eagain_retries: usize = 0;

                    while !self.search_cancel.load(Ordering::Acquire) {
                        if !self.enabled.load(Ordering::Acquire) {
                            break;
                        }

                        match self.start_hw_seek(true, false) {
                            Err(seek_errno) => {
                                let was_cancelled = self.search_cancel.load(Ordering::Acquire)
                                    || !self.enabled.load(Ordering::Acquire)
                                    || seek_errno == libc::ECANCELED;

                                if was_cancelled {
                                    cancelled = true;
                                } else if seek_errno == libc::EINVAL {
                                    // S610 returns EINVAL for FM_EVENT_BD_LMT on a non-wrapping seek;
                                    // confirm we reached the region upper edge before treating as done.
                                    let stopped = self.read_frequency_khz();
                                    scan_failed = stopped != Some(upper_khz);
                                    log_msg!(
                                        self.log,
                                        "search",
                                        "bounded seek EINVAL: stopped_khz={} upper_khz={upper_khz}",
                                        stopped.unwrap_or(0)
                                    );
                                } else if seek_errno == libc::EAGAIN {
                                    if eagain_retries < SEEK_EAGAIN_MAX_RETRIES {
                                        eagain_retries += 1;
                                        thread::sleep(Duration::from_millis(SEEK_EAGAIN_RETRY_MS));
                                        continue;
                                    }

                                    log_msg!(
                                        self.log,
                                        "search",
                                        "seek step failed with persistent EAGAIN after {} retries",
                                        eagain_retries
                                    );
                                    scan_failed = true;
                                } else if !matches!(seek_errno, libc::ENODATA | libc::ERANGE) {
                                    // Standard V4L2 VIDIOC_S_HW_FREQ_SEEK returns ENODATA when no
                                    // further station exists in the band and ERANGE at band limits.
                                    log_msg!(
                                        self.log,
                                        "search",
                                        "seek step failed with errno={seek_errno}"
                                    );
                                    scan_failed = true;
                                }
                                break;
                            }
                            Ok(()) => {
                                eagain_retries = 0;
                                let Some(found_khz) = self.read_frequency_khz() else {
                                    log_msg!(
                                        self.log,
                                        "search",
                                        "failed to read frequency after seek step"
                                    );
                                    scan_failed = true;
                                    break;
                                };

                                if found_khz <= prev_khz || found_khz > upper_khz {
                                    break;
                                }

                                if collector.add(found_khz as i32) == ScanAddResult::Added {
                                    self.sink.send_search_progress(collector.count());
                                }

                                prev_khz = found_khz;

                                if found_khz >= upper_khz {
                                    break;
                                }
                            }
                        }
                    }
                }

                let aborted = self.search_cancel.load(Ordering::Acquire)
                    || !self.enabled.load(Ordering::Acquire);

                if aborted {
                    cancelled = true;
                }

                self.reset_rds_state();

                if self.enabled.load(Ordering::Acquire) {
                    if !self.apply_frequency_khz(saved_khz) {
                        log_msg!(
                            self.log,
                            "search",
                            "failed to restore frequency_khz={saved_khz} after scan"
                        );
                        scan_failed = true;

                        if let Some(actual_khz) = self.read_frequency_khz() {
                            self.current_frequency_khz
                                .store(actual_khz, Ordering::Release);
                            restored_khz = actual_khz;
                            publish_restored_state = true;
                        }
                    }

                    self.rds_generation.fetch_add(1, Ordering::AcqRel);
                    {
                        let mut vol = self.volume.lock().unwrap();
                        let target = vol.desired;

                        if self.v4l2.set_ctrl(protocol::S610_CID_AUDIO_VOLUME, target) {
                            vol.applied = Some(target);
                        }
                    }
                    self.apply_mute(false);
                }
            }
        }

        if publish_restored_state {
            self.publish_state(
                Some(restored_khz as i32),
                None,
                MetricPatch::Absent,
                MetricPatch::Absent,
            );
        }

        if self.enabled.load(Ordering::Acquire) && !cancelled {
            if scan_failed {
                self.sink.send_native_event("search_failed");
            } else {
                let sorted = collector.sorted();
                self.sink.send_search_done(&sorted);
            }
        }

        self.finish_scan_or_seek_volume_sync(&self.search_active);
    }
}
