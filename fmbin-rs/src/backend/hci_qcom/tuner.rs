//! Low-level HCI command transmission and receiver hardware configuration for [`HciCore`].

use std::time::Duration;

use crate::backend::BackendResult;
use crate::backend::hci_qcom::protocol;
use crate::backend::hci_qcom::state::{CMD_TIMEOUT_MS, HciCore, PendingCmd};
use crate::log_msg;

impl HciCore {
    /// Sends an HCI command asynchronously without waiting for `CMD_COMPLETE`.
    pub(super) fn send_cmd_raw(&self, opcode: u16, payload: &[u8]) -> Result<(), &'static str> {
        match self.transport.transmit(opcode, payload) {
            Ok(()) => Ok(()),
            Err(ret) => {
                log_msg!(
                    self.log,
                    "hci",
                    "tx failed opcode=0x{opcode:04x} len={} ret={ret}",
                    payload.len()
                );
                Err("FM HCI transmit failed")
            }
        }
    }

    /// Sends an HCI command and blocks until `HCI_EV_CMD_COMPLETE` (or non-zero `CMD_STATUS`)
    /// arrives or `timeout_ms` elapses. Serialized across threads via `cmd_tx_lock`.
    pub(super) fn send_cmd_sync(
        &self,
        opcode: u16,
        payload: &[u8],
        timeout_ms: u64,
    ) -> Option<(u8, Vec<u8>)> {
        let _tx_guard = self.cmd_tx_lock.lock().unwrap();

        {
            let mut s = self.state.lock().unwrap();
            s.pending_cmd = PendingCmd {
                active: true,
                opcode,
                completed: false,
                status: 0xFF,
                payload: Vec::new(),
            };
        }

        if self.send_cmd_raw(opcode, payload).is_err() {
            self.state.lock().unwrap().pending_cmd.active = false;
            return None;
        }

        let guard = self.state.lock().unwrap();
        let (mut s, _) = self
            .cmd_cond
            .wait_timeout_while(guard, Duration::from_millis(timeout_ms), |st| {
                !st.pending_cmd.completed
            })
            .unwrap();

        let done = s.pending_cmd.completed;
        let status = s.pending_cmd.status;
        let rsp = std::mem::take(&mut s.pending_cmd.payload);
        s.pending_cmd.active = false;

        if !done {
            log_msg!(
                self.log,
                "hci",
                "timeout waiting for CMD_COMPLETE opcode=0x{opcode:04x}"
            );
            return None;
        }

        Some((status, rsp))
    }

    pub(super) fn send_cmd_sync_ok(
        &self,
        opcode: u16,
        payload: &[u8],
        error_message: &'static str,
        timeout_ms: u64,
    ) -> BackendResult {
        let Some((status, _)) = self.send_cmd_sync(opcode, payload, timeout_ms) else {
            log_msg!(self.log, "error", "{error_message}");
            return Err(error_message);
        };

        if status != protocol::FM_HC_STATUS_SUCCESS {
            log_msg!(
                self.log,
                "hci",
                "opcode=0x{opcode:04x} failed controller status={status}"
            );
            log_msg!(self.log, "error", "{error_message}");
            return Err(error_message);
        }

        Ok(())
    }

    /// Sends `HCI_OP_SET_RECV_CONF` with the current region limits, spacing, emphasis, and RDS standard.
    pub(super) fn apply_recv_conf(&self) -> BackendResult {
        let conf = {
            let s = self.state.lock().unwrap();
            protocol::HciFmRecvConfReq {
                emphasis: s.emphasis as u8,
                ch_spacing: protocol::map_spacing_to_hci(s.spacing_khz),
                rds_std: s.rds_standard as u8,
                hlsi: 0,
                band_low_limit: s.lower_band_khz,
                band_high_limit: s.upper_band_khz,
            }
        };

        log_msg!(
            self.log,
            "setup",
            "set recv_conf band={}..{} spacing={} emphasis={} rds_std={}",
            conf.band_low_limit,
            conf.band_high_limit,
            conf.ch_spacing,
            conf.emphasis,
            conf.rds_std
        );

        self.send_cmd_sync_ok(
            protocol::HCI_OP_SET_RECV_CONF,
            &conf.to_bytes(),
            "failed to apply receiver configuration",
            CMD_TIMEOUT_MS,
        )
    }

    /// Writes signal level (`HCI_OP_SET_SIGNAL_THRESHOLD`) and best-effort updates
    /// channel detection SINR threshold via read-modify-write.
    pub(super) fn apply_signal_threshold(&self) -> BackendResult {
        let threshold = self.state.lock().unwrap().signal_threshold;
        let preset = threshold.preset();

        log_msg!(
            self.log,
            "search",
            "set signal_threshold={} qcom_level={} sinr_db={}",
            threshold.as_str(),
            preset.qcom_signal_level,
            preset.sinr_threshold_db
        );

        let sig_level = preset.qcom_signal_level as u8;
        self.send_cmd_sync_ok(
            protocol::HCI_OP_SET_SIGNAL_THRESHOLD,
            &[sig_level],
            "failed to set signal threshold",
            CMD_TIMEOUT_MS,
        )?;

        // Best-effort read-modify-write of channel detection SINR threshold.
        let current_det = self
            .send_cmd_sync(protocol::HCI_OP_GET_CH_DET_THRESHOLD, &[], CMD_TIMEOUT_MS)
            .filter(|(status, _)| *status == protocol::FM_HC_STATUS_SUCCESS)
            .and_then(|(_, rsp)| protocol::HciFmChDetThreshold::from_bytes(&rsp));

        if let Some(mut det) = current_det {
            det.sinr = preset.sinr_threshold_db as i8;
            let _ = self.send_cmd_sync(
                protocol::HCI_OP_SET_CH_DET_THRESHOLD,
                &det.to_bytes(),
                CMD_TIMEOUT_MS,
            );
        }

        Ok(())
    }

    /// Hard-mutes or unmutes receiver audio during scan/spectrum while preserving `soft_mute`.
    pub(super) fn apply_mute(&self, muted: bool) {
        let soft_mute = {
            let mut s = self.state.lock().unwrap();

            if muted {
                s.scan_muted = true;
            } else if !s.scan_muted {
                return;
            } else {
                s.scan_muted = false;
            }

            if !s.enabled {
                return;
            }

            s.soft_mute
        };

        let req = protocol::HciFmMuteModeReq {
            hard_mute: if muted { 3 } else { 0 },
            soft_mute: u8::from(soft_mute),
        };
        let _ = self.send_cmd_raw(protocol::HCI_OP_SET_MUTE_MODE, &req.to_bytes());
    }
}
