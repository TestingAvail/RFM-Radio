//! Shared state and worker coordination for the Samsung Exynos S610 backend.

use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::JoinHandle;

use crate::backend::v4l2_base::V4l2Handle;
use crate::backend::v4l2_exynos::protocol;
use crate::backend::v4l2_exynos::rds::S610RdsDecoder;
use crate::log::Logger;
use crate::protocol::state::EventSink;
use crate::radio::config::StartupRegion;
use crate::radio::spectrum as radio_spectrum;
use crate::sys::signal::ThreadHandle;
use crate::sys::v4l2::V4l2Device;

pub(super) const EXYNOS_LOG: Logger = Logger::new("exynos");
pub(super) const SEARCH_THREAD_STOP_TIMEOUT_MS: u64 = 2_000;

/// Tracks requested vs. hardware-applied S610 audio volume (`0..15`).
///
/// Volume changes during an active seek/scan are deferred so `set_volume` never
/// blocks on a running `VIDIOC_S_HW_FREQ_SEEK` ioctl, and synced once the worker ends.
pub(super) struct VolumeState {
    pub(super) desired: i32,
    pub(super) applied: Option<i32>,
}

/// Shared `Arc`-wrapped runtime internals of [`super::V4l2ExynosBackend`],
/// accessed from the main command thread and background RDS/search/spectrum workers.
pub(super) struct ExynosCore {
    pub(super) log: Logger,
    pub(super) v4l2: V4l2Handle,
    pub(super) sink: Arc<dyn EventSink>,

    /// Serializes V4L2 ioctls across command, RDS, and search/spectrum threads.
    pub(super) ioctl_lock: Mutex<()>,
    /// Held across RDS decoding and `send_radio_state_patch()` so a retune reset
    /// cannot race with an in-flight RDS patch.
    pub(super) rds_decoder: Mutex<S610RdsDecoder>,
    pub(super) volume: Mutex<VolumeState>,

    /// Monotonically incremented on every retune so `rds_worker` drops stale FIFO batches.
    pub(super) rds_generation: AtomicU64,
    pub(super) rds_stop: AtomicBool,
    pub(super) rds_thread_running: AtomicBool,
    pub(super) rds_thread_id: Mutex<Option<ThreadHandle>>,
    pub(super) rds_thread: Mutex<Option<JoinHandle<()>>>,

    /// Background thread slot shared by `seek`, `search`, and `spectrum` (mutually exclusive).
    pub(super) search_thread: Mutex<Option<JoinHandle<()>>>,
    /// Stays `true` if a hung kernel seek ioctl exceeds `search_stop_timeout_ms`, preventing
    /// callers from closing `fd` or spawning an overlapping worker.
    pub(super) search_thread_running: Mutex<bool>,
    pub(super) search_thread_cond: Condvar,
    pub(super) search_stop_timeout_ms: u64,
    pub(super) search_active: AtomicBool,
    pub(super) search_cancel: AtomicBool,
    pub(super) seek_active: AtomicBool,
    pub(super) spectrum_active: AtomicBool,
    pub(super) spectrum_settle_ms: u64,
    pub(super) spectrum_sample_gap_ms: u64,

    pub(super) enabled: AtomicBool,
    pub(super) rds_enabled: AtomicBool,
    pub(super) region: Mutex<StartupRegion>,
    pub(super) spacing_khz: AtomicU32,
    pub(super) current_frequency_khz: AtomicU32,
}

impl ExynosCore {
    pub(super) fn new(dev: Arc<dyn V4l2Device>, sink: Arc<dyn EventSink>) -> Arc<Self> {
        Self::new_with_stop_timeout(dev, sink, SEARCH_THREAD_STOP_TIMEOUT_MS)
    }

    pub(super) fn new_with_stop_timeout(
        dev: Arc<dyn V4l2Device>,
        sink: Arc<dyn EventSink>,
        search_stop_timeout_ms: u64,
    ) -> Arc<Self> {
        Arc::new(Self {
            log: EXYNOS_LOG,
            v4l2: V4l2Handle::new(EXYNOS_LOG, dev),
            sink,
            ioctl_lock: Mutex::new(()),
            rds_decoder: Mutex::new(S610RdsDecoder::new(EXYNOS_LOG)),
            volume: Mutex::new(VolumeState {
                desired: protocol::S610_DEFAULT_VOLUME,
                applied: None,
            }),
            rds_generation: AtomicU64::new(0),
            rds_stop: AtomicBool::new(false),
            rds_thread_running: AtomicBool::new(false),
            rds_thread_id: Mutex::new(None),
            rds_thread: Mutex::new(None),
            search_thread: Mutex::new(None),
            search_thread_running: Mutex::new(false),
            search_thread_cond: Condvar::new(),
            search_stop_timeout_ms,
            search_active: AtomicBool::new(false),
            search_cancel: AtomicBool::new(false),
            seek_active: AtomicBool::new(false),
            spectrum_active: AtomicBool::new(false),
            spectrum_settle_ms: if cfg!(test) {
                0
            } else {
                radio_spectrum::SPECTRUM_SETTLE_MS
            },
            spectrum_sample_gap_ms: if cfg!(test) {
                0
            } else {
                radio_spectrum::SPECTRUM_SAMPLE_GAP_MS
            },
            enabled: AtomicBool::new(false),
            rds_enabled: AtomicBool::new(false),
            region: Mutex::new(StartupRegion::Europe),
            spacing_khz: AtomicU32::new(100),
            current_frequency_khz: AtomicU32::new(87_500),
        })
    }

    /// Returns `true` while a seek, full-band scan, or spectrum sweep owns the tuner.
    pub(super) fn is_busy(&self) -> bool {
        self.search_active.load(Ordering::Acquire)
            || self.seek_active.load(Ordering::Acquire)
            || self.spectrum_active.load(Ordering::Acquire)
    }

    pub(super) fn is_search_worker_running(&self) -> bool {
        *self.search_thread_running.lock().unwrap()
    }
}
