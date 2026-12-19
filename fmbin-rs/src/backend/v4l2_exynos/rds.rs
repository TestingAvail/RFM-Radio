//! Samsung Exynos S610 raw 3-byte RDS block assembler and background FIFO worker.

use std::sync::Arc;
use std::sync::atomic::Ordering;
use std::thread;
use std::time::Duration;

use crate::backend::v4l2_exynos::protocol;
use crate::backend::v4l2_exynos::state::ExynosCore;
use crate::log::Logger;
use crate::log_msg;
use crate::protocol::state::RadioStatePatch;
use crate::rds::group_decoder::RdsGroupDecoder;
use crate::sys::signal;

const RDS_POLL_TIMEOUT_MS: i32 = 50;
const RDS_THREAD_STOP_MAX_ATTEMPTS: usize = 100;
const RDS_THREAD_STOP_POLL_US: u64 = 10_000;
const RDS_READ_BUFFER_BYTES: usize = 480;

/// Assembles 4-block RDS groups from S610's 3-byte raw FIFO entries (`[lo, hi, status]`)
/// and feeds validated groups into [`RdsGroupDecoder`].
pub struct S610RdsDecoder {
    blocks: [u16; 4],
    have_block: [bool; 4],
    decoder: RdsGroupDecoder,
}

impl S610RdsDecoder {
    pub fn new(log: Logger) -> Self {
        Self {
            blocks: [0; 4],
            have_block: [false; 4],
            decoder: RdsGroupDecoder::new(log),
        }
    }

    pub fn reset(&mut self) {
        self.blocks = [0; 4];
        self.have_block = [false; 4];
        self.decoder.reset();
    }

    pub fn process_block(
        &mut self,
        data: u16,
        block_type: u8,
        errors: u8,
    ) -> Option<RadioStatePatch> {
        // Reject any block with error-correction bits to avoid false-positive CRC
        // passes on PI, ECC, and text segments, and reset the in-flight group.
        if errors != 0 {
            self.have_block = [false; 4];
            return None;
        }

        if block_type == protocol::S610_RDS_BLK_A {
            self.have_block = [false; 4];
            self.blocks[0] = data;
            self.have_block[0] = true;
            return None;
        }

        if !self.have_block[0] {
            return None;
        }

        if block_type == protocol::S610_RDS_BLK_B {
            self.blocks[1] = data;
            self.have_block[1] = true;
            return None;
        }

        if !self.have_block[1] {
            self.have_block = [false; 4];
            return None;
        }

        if block_type == protocol::S610_RDS_BLK_C || block_type == protocol::S610_RDS_BLK_C_PRIME {
            self.blocks[2] = data;
            self.have_block[2] = true;
            return None;
        }

        if block_type == protocol::S610_RDS_BLK_D {
            self.blocks[3] = data;
            self.have_block[3] = true;
            let have_c = self.have_block[2];
            let have_d = self.have_block[3];
            let [a, b, c, d] = self.blocks;
            self.have_block = [false; 4];
            return self.decoder.process_group(a, b, c, d, have_c, have_d);
        }

        None
    }
}

impl ExynosCore {
    /// Enables or disables raw 3-byte RDS FIFO mode (`S610_CID_RDS_ON = 1`, never `5`
    /// which activates the broken in-kernel parser).
    pub(super) fn apply_rds(&self, enable: bool) -> bool {
        let mode = if enable {
            protocol::S610_RDS_ENABLE_RAW
        } else {
            protocol::S610_RDS_DISABLE
        };

        if !self.v4l2.set_ctrl(protocol::S610_CID_RDS_ON, mode) {
            return false;
        }

        self.rds_enabled.store(enable, Ordering::Release);
        true
    }

    /// Non-blocking drain of leftover RDS bytes after tune/seek.
    /// Uses `poll(0)` before each read because `s610_radio_fops_read` blocks when empty.
    pub(super) fn drain_rds_fifo(&self) {
        let Some(fd) = self.v4l2.fd() else {
            return;
        };

        let mut discard = [0u8; RDS_READ_BUFFER_BYTES];
        let orig_flags = self.v4l2.dev.get_fd_flags(fd).ok();
        let was_blocking = orig_flags.filter(|&f| (f & libc::O_NONBLOCK) == 0);

        if let Some(flags) = was_blocking {
            let _ = self.v4l2.dev.set_fd_flags(fd, flags | libc::O_NONBLOCK);
        }

        // s610_radio_fops_read blocks on wait_event_interruptible when is_rds_new == 0,
        // so poll() before draining any buffered packets.
        while matches!(self.v4l2.dev.poll_readable(fd, 0), Ok(true)) {
            match self.v4l2.dev.read_bytes(fd, &mut discard) {
                Ok(n) if n > 0 => {}
                _ => break,
            }
        }

        if let Some(flags) = was_blocking {
            let _ = self.v4l2.dev.set_fd_flags(fd, flags);
        }
    }

    /// Clears decoder state and emits an empty RDS reset patch under `rds_decoder` lock.
    pub(super) fn reset_rds_state(&self) {
        self.rds_generation.fetch_add(1, Ordering::AcqRel);
        // Hold `rds_decoder` across patch emission so `rds_worker` cannot publish
        // stale metadata from the previous station after this reset patch.
        let mut decoder = self.rds_decoder.lock().unwrap();
        decoder.reset();
        let patch = RadioStatePatch::station_metadata_reset();
        self.sink.send_radio_state_patch(&patch);
    }

    pub(super) fn start_rds_thread(self: &Arc<Self>) {
        if !self.stop_rds_thread() {
            return;
        }

        self.rds_stop.store(false, Ordering::Release);
        self.rds_thread_running.store(true, Ordering::Release);
        let core = Arc::clone(self);
        let spawned = thread::Builder::new()
            .name("fm-s610-rds".into())
            .spawn(move || core.rds_worker());

        match spawned {
            Ok(handle) => {
                *self.rds_thread.lock().unwrap() = Some(handle);
            }
            Err(_) => {
                self.rds_thread_running.store(false, Ordering::Release);
            }
        }
    }

    pub(super) fn stop_rds_thread(&self) -> bool {
        self.rds_stop.store(true, Ordering::Release);
        let handle = self.rds_thread.lock().unwrap().take();

        if let Some(join_handle) = handle {
            signal::install_event_interrupt_handler();

            for _ in 0..RDS_THREAD_STOP_MAX_ATTEMPTS {
                if !self.rds_thread_running.load(Ordering::Acquire) {
                    break;
                }

                if let Some(tid) = *self.rds_thread_id.lock().unwrap() {
                    signal::interrupt_thread(tid);
                }

                thread::sleep(Duration::from_micros(RDS_THREAD_STOP_POLL_US));
            }

            if !self.rds_thread_running.load(Ordering::Acquire) {
                let _ = join_handle.join();
                *self.rds_thread_id.lock().unwrap() = None;
                return true;
            }

            log_msg!(
                self.log,
                "rds",
                "RDS worker did not exit within teardown bound"
            );
            // Drop JoinHandle (detaches thread) without blocking forever.
            drop(join_handle);
            return false;
        }

        !self.rds_thread_running.load(Ordering::Acquire)
    }

    fn rds_batch_stale(&self, gen_id: u64, check_search: bool) -> bool {
        let stopped =
            self.rds_stop.load(Ordering::Acquire) || !self.enabled.load(Ordering::Acquire);
        let search_busy = check_search && self.is_busy();
        let gen_changed = gen_id != self.rds_generation.load(Ordering::Acquire);
        stopped || search_busy || gen_changed
    }

    /// Background loop polling `/dev/radio0` for 3-byte raw RDS tuples and discarding
    /// batches whose `rds_generation` changed while waiting for I/O.
    fn rds_worker(&self) {
        signal::install_event_interrupt_handler();
        signal::unblock_event_interrupt_signal();
        *self.rds_thread_id.lock().unwrap() = Some(signal::current_thread_handle());

        let mut buf = [0u8; RDS_READ_BUFFER_BYTES];

        while !self.rds_stop.load(Ordering::Acquire) && self.enabled.load(Ordering::Acquire) {
            let Some(fd) = self.v4l2.fd() else {
                thread::sleep(Duration::from_millis(20));
                continue;
            };

            if !self.rds_enabled.load(Ordering::Acquire) || self.is_busy() {
                thread::sleep(Duration::from_millis(20));
                continue;
            }

            let gen_id = self.rds_generation.load(Ordering::Acquire);

            if !matches!(
                self.v4l2.dev.poll_readable(fd, RDS_POLL_TIMEOUT_MS),
                Ok(true)
            ) {
                continue;
            }

            if self.rds_batch_stale(gen_id, true) {
                continue;
            }

            let Ok(nread) = self.v4l2.dev.read_bytes(fd, &mut buf) else {
                continue;
            };

            if nread == 0 || self.rds_batch_stale(gen_id, true) {
                continue;
            }

            for chunk in buf[..nread]
                .as_chunks::<{ protocol::S610_RDS_BLOCK_SIZE }>()
                .0
            {
                let mut decoder = self.rds_decoder.lock().unwrap();

                if self.rds_batch_stale(gen_id, false) {
                    break;
                }

                let data = u16::from_le_bytes([chunk[0], chunk[1]]);
                let status = chunk[2];
                let blk_type = status & protocol::S610_RDS_BLK_TYPE_MASK;
                let errors =
                    (status >> protocol::S610_RDS_ERRORS_SHIFT) & protocol::S610_RDS_ERRORS_MASK;

                // Keep `rds_decoder` locked across publication so `reset_rds_state()`
                // cannot interleave a station reset ahead of a patch from the old generation.
                if let Some(patch) = decoder.process_block(data, blk_type, errors) {
                    self.sink.send_radio_state_patch(&patch);
                }
            }
        }

        self.rds_thread_running.store(false, Ordering::Release);
    }
}
