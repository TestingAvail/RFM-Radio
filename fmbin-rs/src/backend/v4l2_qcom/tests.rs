use super::*;
use crate::protocol::state::RecordingEventSink;
use crate::sys::v4l2::{V4l2Capability, V4l2Device};
use std::collections::{HashMap, VecDeque};
use std::io;
use std::sync::atomic::AtomicUsize;

struct FakeQcomSysOps {
    mode: types::V4l2BootstrapMode,
    props: Mutex<HashMap<String, String>>,
    shell_rc: AtomicI32,
    shell_cmds: Mutex<Vec<String>>,
    dev: Arc<FakeV4l2>,
}

impl FakeQcomSysOps {
    fn direct(dev: Arc<FakeV4l2>) -> Arc<Self> {
        Arc::new(Self {
            mode: types::V4l2BootstrapMode::Direct,
            props: Mutex::new(HashMap::new()),
            shell_rc: AtomicI32::new(0),
            shell_cmds: Mutex::new(Vec::new()),
            dev,
        })
    }

    fn firmware(dev: Arc<FakeV4l2>, hw_fm_init: &str, shell_rc: i32) -> Arc<Self> {
        let mut props = HashMap::new();
        props.insert("hw.fm.init".into(), hw_fm_init.into());
        Arc::new(Self {
            mode: types::V4l2BootstrapMode::FirmwareThenDirect,
            props: Mutex::new(props),
            shell_rc: AtomicI32::new(shell_rc),
            shell_cmds: Mutex::new(Vec::new()),
            dev,
        })
    }
}

impl QcomSysOps for FakeQcomSysOps {
    fn sleep_us(&self, usec: u64) {
        if usec <= 10_000 {
            thread::sleep(Duration::from_micros(200));
        }
    }

    fn read_prop(&self, name: &str) -> String {
        self.props
            .lock()
            .unwrap()
            .get(name)
            .cloned()
            .unwrap_or_default()
    }

    fn write_prop(&self, name: &str, value: &str) -> bool {
        self.props.lock().unwrap().insert(name.into(), value.into());
        true
    }

    fn file_exists(&self, _path: &str) -> bool {
        false
    }

    fn is_executable(&self, _path: &str) -> bool {
        false
    }

    fn run_shell(&self, cmd: &str) -> i32 {
        self.shell_cmds.lock().unwrap().push(cmd.into());
        self.shell_rc.load(Ordering::SeqCst)
    }

    fn select_bootstrap_mode(&self) -> types::V4l2BootstrapMode {
        self.mode
    }

    fn interrupt_event_thread(&self, _handle: ThreadHandle) {
        self.dev.wake_waiters();
    }
}

struct FakeV4l2 {
    ctrls_written: Mutex<Vec<(u32, i32)>>,
    events: Mutex<(VecDeque<io::Result<Vec<u8>>>, bool)>,
    events_cv: std::sync::Condvar,
    sinr_value: Mutex<Option<i32>>,
    tuner_signal: AtomicI32,
    tuner_rxsubchans: AtomicI32,
    dqbuf_enotty: AtomicBool,
    fail_rds_on: AtomicBool,
    fail_optional_controls: AtomicBool,
    fd_flags: AtomicI32,
    max_dqbuf_len: AtomicUsize,
    tuner_state: Mutex<v4l2::V4l2Tuner>,
    ignore_set_tuner: AtomicBool,
}

impl FakeV4l2 {
    fn new() -> Arc<Self> {
        Arc::new(Self {
            ctrls_written: Mutex::new(Vec::new()),
            events: Mutex::new((VecDeque::new(), false)),
            events_cv: std::sync::Condvar::new(),
            sinr_value: Mutex::new(Some(14)),
            tuner_signal: AtomicI32::new((-72i8) as u8 as i32),
            tuner_rxsubchans: AtomicI32::new(v4l2::V4L2_TUNER_SUB_STEREO as i32),
            dqbuf_enotty: AtomicBool::new(false),
            fail_rds_on: AtomicBool::new(false),
            fail_optional_controls: AtomicBool::new(false),
            fd_flags: AtomicI32::new(libc::O_NONBLOCK),
            max_dqbuf_len: AtomicUsize::new(256),
            tuner_state: Mutex::new(v4l2::V4l2Tuner {
                rangelow: khz_to_freq(87_500),
                rangehigh: khz_to_freq(108_000),
                audmode: v4l2::V4L2_TUNER_MODE_STEREO,
                ..v4l2::V4l2Tuner::default()
            }),
            ignore_set_tuner: AtomicBool::new(false),
        })
    }

    fn push_event(&self, evt: io::Result<Vec<u8>>) {
        let mut guard = self.events.lock().unwrap();
        guard.0.push_back(evt);
        self.events_cv.notify_all();
    }

    fn wake_waiters(&self) {
        let mut guard = self.events.lock().unwrap();
        guard.1 = true;
        self.events_cv.notify_all();
    }
}

impl V4l2Device for FakeV4l2 {
    fn open(&self, _path: &str) -> io::Result<i32> {
        Ok(42)
    }

    fn close(&self, _fd: i32) {}

    fn querycap(&self, _fd: i32) -> io::Result<V4l2Capability> {
        Ok(V4l2Capability {
            version: 0x040100,
            ..V4l2Capability::default()
        })
    }

    fn get_ctrl(&self, _fd: i32, id: u32) -> io::Result<i32> {
        if id == qcom_controls::V4L2_CTRL_IRIS_SINR {
            return self
                .sinr_value
                .lock()
                .unwrap()
                .ok_or_else(|| io::Error::from_raw_os_error(libc::EINVAL));
        }

        Ok(0)
    }

    fn set_ctrl(&self, _fd: i32, id: u32, value: i32) -> io::Result<()> {
        self.ctrls_written.lock().unwrap().push((id, value));

        if id == qcom_controls::V4L2_CTRL_RDS_ON && self.fail_rds_on.load(Ordering::SeqCst) {
            return Err(io::Error::from_raw_os_error(libc::EIO));
        }

        if self.fail_optional_controls.load(Ordering::SeqCst)
            && matches!(
                id,
                qcom_controls::V4L2_CTRL_ANTENNA
                    | qcom_controls::V4L2_CTRL_AF_JUMP
                    | qcom_controls::V4L2_CTRL_SOFT_MUTE
            )
        {
            return Err(io::Error::from_raw_os_error(libc::EINVAL));
        }

        Ok(())
    }

    fn get_tuner(&self, _fd: i32, tuner: &mut v4l2::V4l2Tuner) -> io::Result<()> {
        let state = *self.tuner_state.lock().unwrap();
        tuner.rangelow = state.rangelow;
        tuner.rangehigh = state.rangehigh;
        tuner.audmode = state.audmode;
        tuner.signal = self.tuner_signal.load(Ordering::SeqCst);
        tuner.rxsubchans = self.tuner_rxsubchans.load(Ordering::SeqCst) as u32;
        Ok(())
    }

    fn set_tuner(&self, _fd: i32, tuner: &v4l2::V4l2Tuner) -> io::Result<()> {
        if !self.ignore_set_tuner.load(Ordering::SeqCst) {
            *self.tuner_state.lock().unwrap() = *tuner;
        }
        Ok(())
    }

    fn get_frequency(&self, _fd: i32, freq: &mut v4l2::V4l2Frequency) -> io::Result<()> {
        freq.frequency = khz_to_freq(101_100);
        Ok(())
    }

    fn set_frequency(&self, _fd: i32, _freq: &v4l2::V4l2Frequency) -> io::Result<()> {
        Ok(())
    }

    fn hw_freq_seek(&self, _fd: i32, _seek: &v4l2::V4l2HwFreqSeek) -> io::Result<()> {
        Ok(())
    }

    fn dqbuf(&self, _fd: i32, _buf_type: u32, _index: u32, dst: &mut [u8]) -> io::Result<usize> {
        if dst.len() > self.max_dqbuf_len.load(Ordering::SeqCst) {
            return Err(io::Error::from_raw_os_error(libc::EINVAL));
        }
        if self.dqbuf_enotty.load(Ordering::SeqCst) {
            return Err(io::Error::from_raw_os_error(libc::ENOTTY));
        }

        let mut guard = self.events.lock().unwrap();

        while guard.0.is_empty() && !guard.1 {
            guard = self.events_cv.wait(guard).unwrap();
        }

        match guard.0.pop_front() {
            Some(Ok(bytes)) => {
                dst[..bytes.len()].copy_from_slice(&bytes);
                Ok(bytes.len())
            }
            Some(Err(e)) => Err(e),
            None => Err(io::Error::from_raw_os_error(libc::EINTR)),
        }
    }

    fn read_bytes(&self, _fd: i32, _dst: &mut [u8]) -> io::Result<usize> {
        Ok(0)
    }

    fn read_rtc6226_fifo(
        &self,
        _fd: i32,
        fifo: v4l2::Rtc6226Fifo,
        dst: &mut [u8; 256],
    ) -> io::Result<usize> {
        if fifo == v4l2::Rtc6226Fifo::SearchList {
            return Err(io::Error::from_raw_os_error(libc::EOPNOTSUPP));
        }

        let mut guard = self.events.lock().unwrap();

        while guard.0.is_empty() && !guard.1 {
            guard = self.events_cv.wait(guard).unwrap();
        }

        match guard.0.pop_front() {
            Some(Ok(bytes)) => {
                dst[..bytes.len()].copy_from_slice(&bytes);
                Ok(bytes.len())
            }
            Some(Err(e)) => Err(e),
            None => Err(io::Error::from_raw_os_error(libc::EIO)),
        }
    }

    fn get_fd_flags(&self, _fd: i32) -> io::Result<i32> {
        Ok(self.fd_flags.load(Ordering::SeqCst))
    }

    fn set_fd_flags(&self, _fd: i32, flags: i32) -> io::Result<()> {
        self.fd_flags.store(flags, Ordering::SeqCst);
        Ok(())
    }

    fn poll_readable(&self, _fd: i32, _timeout_ms: i32) -> io::Result<bool> {
        Ok(false)
    }
}

#[test]
fn classifies_bootstrap_modes() {
    assert_eq!(
        classify_v4l2_bootstrap_mode("", false),
        types::V4l2BootstrapMode::Direct
    );
    assert_eq!(
        classify_v4l2_bootstrap_mode("stopped", false),
        types::V4l2BootstrapMode::FirmwareThenDirect
    );
    assert_eq!(
        classify_v4l2_bootstrap_mode("", true),
        types::V4l2BootstrapMode::FirmwareThenDirect
    );
}

#[test]
fn direct_enable_preserves_rds_before_band_and_switches_sinr_to_rmssi() {
    let dev = FakeV4l2::new();
    dev.push_event(Ok(vec![0])); // RADIO_READY
    let sink = RecordingEventSink::new();
    let sys = FakeQcomSysOps::direct(dev.clone());
    let backend = V4l2QcomBackend::with_deps(QcomVariant::Iris, dev.clone(), sink.clone(), sys);

    let cfg = StartupConfig {
        frequency_khz: 101_100,
        region: StartupRegion::Europe,
        spacing_khz: 100,
        stereo: true,
        soft_mute: true,
        antenna: 0,
        auto_af: true,
    };
    backend.enable(&cfg).unwrap();
    assert!(backend.is_event_thread_started());

    // Verify RDS_ON precedes REGION and unmute (AUDIO_MUTE=0) is last.
    let ctrls = dev.ctrls_written.lock().unwrap().clone();
    let rds_pos = ctrls
        .iter()
        .position(|&(id, _)| id == qcom_controls::V4L2_CTRL_RDS_ON)
        .unwrap();
    let region_pos = ctrls
        .iter()
        .position(|&(id, _)| id == qcom_controls::V4L2_CTRL_REGION)
        .unwrap();
    assert!(
        rds_pos < region_pos,
        "RDS_ON must precede REGION: {ctrls:?}"
    );
    assert_eq!(ctrls.last(), Some(&(v4l2::V4L2_CID_AUDIO_MUTE, 0)));

    // Metric polling: SINR first, then fallback to RMSSI clearing SINR.
    backend.clear_metric_settle_for_test();
    assert!(backend.request_signal_metric());
    *dev.sinr_value.lock().unwrap() = None;
    assert!(backend.request_signal_metric());

    let lines = sink.take_lines();
    assert!(
        lines.contains(&r#"{"type":"state","sinr":14}"#.to_owned()),
        "lines={lines:?}"
    );
    assert!(
        lines.contains(&r#"{"type":"state","rmssi":-72,"sinr":null}"#.to_owned()),
        "lines={lines:?}"
    );

    backend.shutdown();
    assert!(!backend.is_event_thread_started());
}

#[test]
fn firmware_fallback_to_direct_and_rollback_on_rds_error() {
    let dev = FakeV4l2::new();
    dev.fail_rds_on.store(true, Ordering::SeqCst);
    dev.push_event(Ok(vec![0]));
    let sink = RecordingEventSink::new();
    let sys = FakeQcomSysOps::firmware(dev.clone(), "0", 1);
    let backend = V4l2QcomBackend::with_deps(QcomVariant::Iris, dev.clone(), sink, sys);

    let cfg = StartupConfig {
        frequency_khz: 90_000,
        region: StartupRegion::Europe,
        spacing_khz: 100,
        stereo: true,
        soft_mute: true,
        antenna: 0,
        auto_af: false,
    };
    assert_eq!(backend.enable(&cfg), Err(ERR_FAILED));
    assert!(backend.core.direct_v4l2_transport.load(Ordering::Acquire));
    assert!(!backend.is_event_thread_started());
}

#[test]
fn rtc6226_switches_to_fifo_read_on_enotty_and_reports_rxsubchans_stereo() {
    let dev = FakeV4l2::new();
    dev.dqbuf_enotty.store(true, Ordering::SeqCst);
    dev.fail_optional_controls.store(true, Ordering::SeqCst);
    dev.push_event(Ok(vec![0])); // RADIO_READY over FIFO read()
    let sink = RecordingEventSink::new();
    let sys = FakeQcomSysOps::direct(dev.clone());
    let backend = V4l2QcomBackend::with_deps(QcomVariant::Rtc6226, dev.clone(), sink.clone(), sys);

    let cfg = StartupConfig {
        frequency_khz: 98_500,
        region: StartupRegion::Europe,
        spacing_khz: 100,
        stereo: true,
        soft_mute: true,
        antenna: 0,
        auto_af: true,
    };
    backend.enable(&cfg).unwrap();
    assert_eq!(dev.fd_flags.load(Ordering::SeqCst) & libc::O_NONBLOCK, 0);
    {
        let written = dev.ctrls_written.lock().unwrap();
        assert!(
            written
                .iter()
                .any(|(id, _)| *id == qcom_controls::V4L2_CTRL_RDS_ON)
        );
        assert!(
            written
                .iter()
                .any(|(id, _)| *id == qcom_controls::V4L2_CTRL_RDS_STANDARD)
        );
        assert!(
            written
                .iter()
                .any(|(id, value)| *id == qcom_controls::V4L2_CTRL_ANTENNA && *value == 0),
            "RTC6226 antenna selection must be sent during startup: {written:?}"
        );
        assert!(
            written
                .iter()
                .any(|(id, value)| *id == qcom_controls::V4L2_CTRL_AF_JUMP && *value == 1),
            "RTC6226 auto AF must be applied during startup: {written:?}"
        );
        assert!(!written.iter().any(|(id, _)| {
            matches!(
                *id,
                qcom_controls::V4L2_CTRL_RDS_GROUP_PROC
                    | qcom_controls::V4L2_CTRL_RDS_GROUP_MASK
                    | qcom_controls::V4L2_CTRL_RDS_DATA_BUFFER
                    | qcom_controls::V4L2_CTRL_PS_ALL
            )
        }));
    }
    backend
        .set_signal_threshold(SignalThreshold::Strong)
        .unwrap();
    assert!(
        dev.ctrls_written
            .lock()
            .unwrap()
            .contains(&(qcom_controls::V4L2_CTRL_SIGNAL_THRESHOLD, 16))
    );

    backend.clear_metric_settle_for_test();
    assert!(backend.request_signal_metric());
    dev.tuner_rxsubchans.store(0, Ordering::SeqCst);
    assert!(backend.request_signal_metric());

    let lines = sink.take_lines();
    assert!(
        lines.contains(&r#"{"type":"state","stereo":true}"#.to_owned()),
        "lines={lines:?}"
    );
    assert!(
        lines.contains(&r#"{"type":"state","rmssi":-72}"#.to_owned()),
        "lines={lines:?}"
    );
    assert!(
        lines.contains(&r#"{"type":"state","stereo":false}"#.to_owned()),
        "lines={lines:?}"
    );

    backend.shutdown();
}

#[test]
fn rtc6226_event_thread_survives_transient_dqbuf_errors() {
    let dev = FakeV4l2::new();
    dev.push_event(Err(io::Error::from_raw_os_error(libc::EAGAIN)));
    dev.push_event(Err(io::Error::from_raw_os_error(libc::EINTR)));
    dev.push_event(Ok(vec![0])); // RADIO_READY
    let sink = RecordingEventSink::new();
    let sys = FakeQcomSysOps::direct(dev.clone());
    let backend = V4l2QcomBackend::with_deps(QcomVariant::Rtc6226, dev, sink, sys);

    let cfg = StartupConfig {
        frequency_khz: 98_500,
        region: StartupRegion::Europe,
        spacing_khz: 100,
        stereo: true,
        soft_mute: true,
        antenna: 0,
        auto_af: false,
    };

    backend.enable(&cfg).unwrap();
    assert!(backend.is_event_thread_started());
    backend.shutdown();
}

#[test]
fn rtc6226_fatal_event_fifo_error_marks_backend_disabled() {
    let dev = FakeV4l2::new();
    dev.push_event(Ok(vec![0])); // RADIO_READY
    let sink = RecordingEventSink::new();
    let sys = FakeQcomSysOps::direct(dev.clone());
    let backend = V4l2QcomBackend::with_deps(QcomVariant::Rtc6226, dev.clone(), sink.clone(), sys);

    let cfg = StartupConfig {
        frequency_khz: 98_500,
        region: StartupRegion::Europe,
        spacing_khz: 100,
        stereo: true,
        soft_mute: true,
        antenna: 0,
        auto_af: false,
    };

    backend.enable(&cfg).unwrap();
    dev.push_event(Err(io::Error::from_raw_os_error(libc::EIO)));
    for _ in 0..100 {
        if !backend.core.enabled.load(Ordering::Acquire) {
            break;
        }
        thread::sleep(Duration::from_millis(2));
    }

    assert!(!backend.core.enabled.load(Ordering::Acquire));
    assert!(
        sink.take_lines()
            .iter()
            .any(|line| line == r#"{"type":"disabled"}"#)
    );
    backend.shutdown();
    assert!(!backend.is_event_thread_started());
}

#[test]
fn rtc6226_reads_search_list_fifo_and_rejects_unsupported_indices() {
    // Closed FFI selector enum rejects invalid / out-of-range indices before reaching libc::read.
    assert_eq!(
        v4l2::Rtc6226Fifo::from_index(0),
        Some(v4l2::Rtc6226Fifo::SearchList)
    );
    assert_eq!(v4l2::Rtc6226Fifo::from_index(6), None);
    assert_eq!(v4l2::Rtc6226Fifo::from_index(257), None);
    assert_eq!(v4l2::Rtc6226Fifo::from_index(usize::MAX), None);
    assert_eq!(
        v4l2::Rtc6226Fifo::from_index(types::TAVARUA_BUF_EVENTS),
        Some(v4l2::Rtc6226Fifo::Events)
    );
    assert_eq!(
        v4l2::Rtc6226Fifo::from_index(types::TAVARUA_BUF_SEARCH_LIST),
        Some(v4l2::Rtc6226Fifo::SearchList)
    );

    let dev = FakeV4l2::new();
    let sink = RecordingEventSink::new();
    let sys = FakeQcomSysOps::direct(dev.clone());
    let backend = V4l2QcomBackend::with_deps(QcomVariant::Rtc6226, dev.clone(), sink, sys);
    backend.init().unwrap();

    dev.push_event(Ok(vec![1, 0x00, 0x01]));
    let mut buf = [0u8; 64];
    let bytes = backend
        .core
        .read_buffer(&mut buf, types::TAVARUA_BUF_SEARCH_LIST)
        .unwrap();
    assert_eq!(bytes, 3);
    assert_eq!(&buf[..bytes], &[1, 0x00, 0x01]);

    dev.dqbuf_enotty.store(true, Ordering::SeqCst);
    let err_search_list_fallback = backend
        .core
        .read_buffer(&mut buf, types::TAVARUA_BUF_SEARCH_LIST)
        .unwrap_err();
    assert_eq!(
        err_search_list_fallback.raw_os_error(),
        Some(libc::EOPNOTSUPP)
    );

    let err_huge = backend.core.read_buffer(&mut buf, 999).unwrap_err();
    assert_eq!(err_huge.raw_os_error(), Some(libc::EOPNOTSUPP));

    backend.shutdown();
}

#[test]
fn rtc6226_band_setup_rejects_mismatched_driver_reported_state() {
    let dev = FakeV4l2::new();
    dev.ignore_set_tuner.store(true, Ordering::SeqCst);
    dev.push_event(Ok(vec![0])); // RADIO_READY
    let sink = RecordingEventSink::new();
    let sys = FakeQcomSysOps::direct(dev.clone());
    let backend = V4l2QcomBackend::with_deps(QcomVariant::Rtc6226, dev, sink, sys);

    let cfg = StartupConfig {
        frequency_khz: 80_000,
        region: StartupRegion::Japan,
        spacing_khz: 100,
        stereo: true,
        soft_mute: true,
        antenna: 0,
        auto_af: false,
    };

    assert_eq!(backend.enable(&cfg), Err(ERR_CANT_SET_REGION));
    assert!(!backend.is_event_thread_started());
    backend.shutdown();
}

#[test]
fn rtc6226_volume_uses_standard_v4l2_audio_volume_control() {
    let dev = FakeV4l2::new();
    let sink = RecordingEventSink::new();
    let sys = FakeQcomSysOps::direct(dev.clone());
    let backend = V4l2QcomBackend::with_deps(QcomVariant::Rtc6226, dev.clone(), sink, sys);

    backend.init().unwrap();
    backend.set_volume(0).unwrap();
    backend.set_volume(15).unwrap();
    assert_eq!(
        backend.set_volume(-1),
        Err(ERR_FAILED),
        "negative volume must be rejected"
    );
    assert_eq!(
        backend.set_volume(16),
        Err(ERR_FAILED),
        "volume above the chip's 0..15 range must be rejected"
    );

    let writes = dev.ctrls_written.lock().unwrap();
    let volume_writes: Vec<_> = writes
        .iter()
        .filter(|(id, _)| *id == v4l2::V4L2_CID_AUDIO_VOLUME)
        .map(|(_, value)| *value)
        .collect();
    assert_eq!(volume_writes, vec![0, 15]);
    drop(writes);

    backend.shutdown();
}

#[test]
fn rtc6226_discards_af_list_for_a_different_tuned_station() {
    let dev = FakeV4l2::new();
    dev.push_event(Ok(vec![0])); // RADIO_READY
    let sink = RecordingEventSink::new();
    let sys = FakeQcomSysOps::direct(dev.clone());
    let backend = V4l2QcomBackend::with_deps(QcomVariant::Rtc6226, dev.clone(), sink.clone(), sys);

    let cfg = StartupConfig {
        frequency_khz: 98_500,
        region: StartupRegion::Europe,
        spacing_khz: 100,
        stereo: true,
        soft_mute: true,
        antenna: 0,
        auto_af: false,
    };

    backend.enable(&cfg).unwrap();

    let mut stale_af = Vec::new();
    stale_af.extend_from_slice(&99_500u32.to_le_bytes()); // AF list belongs to old station
    stale_af.extend_from_slice(&0x7756u16.to_be_bytes());
    stale_af.push(1);
    stale_af.extend_from_slice(&104_300u32.to_le_bytes());

    // The event and the FIFO payload are queued separately. TUNE_SUCC is a
    // sentinel proving the preceding AF event was fully processed.
    dev.push_event(Ok(vec![15, 1])); // NEW_AF_LIST, TUNE_SUCC
    dev.push_event(Ok(stale_af));

    for _ in 0..100 {
        if sink
            .lines()
            .iter()
            .any(|line| line.contains("\"frequency\""))
        {
            break;
        }
        thread::sleep(Duration::from_millis(1));
    }

    let lines = sink.lines();
    assert!(lines.iter().any(|line| line.contains("\"frequency\"")));
    assert!(
        !lines.iter().any(|line| line.contains("af_khz")),
        "stale AF list must not be published: {lines:?}"
    );
    backend.shutdown();
}

#[test]
fn rtc6226_ignores_qualcomm_only_oda_group_filter_control() {
    let dev = FakeV4l2::new();
    dev.push_event(Ok(vec![0])); // RADIO_READY
    let sink = RecordingEventSink::new();
    let sys = FakeQcomSysOps::direct(dev.clone());
    let backend = V4l2QcomBackend::with_deps(QcomVariant::Rtc6226, dev.clone(), sink.clone(), sys);

    let cfg = StartupConfig {
        frequency_khz: 98_500,
        region: StartupRegion::Europe,
        spacing_khz: 100,
        stereo: true,
        soft_mute: true,
        antenna: 0,
        auto_af: false,
    };

    backend.enable(&cfg).unwrap();
    dev.push_event(Ok(vec![19, 1])); // NEW_ODA followed by TUNE_SUCC sentinel
    for _ in 0..100 {
        if sink
            .lines()
            .iter()
            .any(|line| line.contains("\"frequency\""))
        {
            break;
        }
        thread::sleep(Duration::from_millis(1));
    }

    assert!(
        sink.lines()
            .iter()
            .any(|line| line.contains("\"frequency\""))
    );
    assert!(
        !dev.ctrls_written
            .lock()
            .unwrap()
            .iter()
            .any(|(id, _)| *id == qcom_controls::V4L2_CTRL_RDS_GROUP_MASK)
    );
    backend.shutdown();
}

#[test]
fn rtc6226_exposes_antenna_and_auto_af_controls_but_not_iris_notch() {
    let dev = FakeV4l2::new();
    let sink = RecordingEventSink::new();
    let sys = FakeQcomSysOps::direct(dev.clone());
    let backend = V4l2QcomBackend::with_deps(QcomVariant::Rtc6226, dev.clone(), sink, sys);

    backend.init().unwrap();

    assert_eq!(backend.set_antenna(1), Ok(()));
    assert_eq!(backend.set_antenna(2), Err(ERR_INVALID_ANTENNA));
    assert_eq!(backend.set_auto_af(true), Ok(()));
    assert_eq!(backend.set_auto_af(false), Ok(()));
    assert_eq!(backend.set_notch_filter(1), Err(ERR_UNSUPPORTED));
    assert_eq!(backend.set_power_mode(true), Ok(()));
    assert_eq!(backend.set_power_mode(false), Ok(()));

    let controls = dev.ctrls_written.lock().unwrap();
    assert!(controls.contains(&(qcom_controls::V4L2_CTRL_ANTENNA, 1)));
    assert!(controls.contains(&(qcom_controls::V4L2_CTRL_AF_JUMP, 1)));
    assert!(controls.contains(&(qcom_controls::V4L2_CTRL_AF_JUMP, 0)));
    assert!(controls.contains(&(qcom_controls::V4L2_CTRL_LOW_POWER_MODE, 1)));
    assert!(controls.contains(&(qcom_controls::V4L2_CTRL_LOW_POWER_MODE, 0)));
    assert!(
        !controls
            .iter()
            .any(|(id, _)| *id == qcom_controls::V4L2_CTRL_SET_NOTCH_FILTER)
    );
    drop(controls);

    backend.shutdown();
}

#[test]
fn iris_antenna_selection_keeps_the_full_u8_control_range() {
    let dev = FakeV4l2::new();
    let sink = RecordingEventSink::new();
    let sys = FakeQcomSysOps::direct(dev.clone());
    let backend = V4l2QcomBackend::with_deps(QcomVariant::Iris, dev.clone(), sink, sys);

    backend.init().unwrap();
    assert_eq!(backend.set_antenna(2), Ok(()));
    assert!(
        dev.ctrls_written
            .lock()
            .unwrap()
            .contains(&(qcom_controls::V4L2_CTRL_ANTENNA, 2))
    );
    backend.shutdown();
}

#[test]
fn rtc6226_driver_error_terminates_active_search() {
    let dev = FakeV4l2::new();
    dev.push_event(Ok(vec![0])); // RADIO_READY
    let sink = RecordingEventSink::new();
    let sys = FakeQcomSysOps::direct(dev.clone());
    let backend = V4l2QcomBackend::with_deps(QcomVariant::Rtc6226, dev.clone(), sink.clone(), sys);

    let cfg = StartupConfig {
        frequency_khz: 98_500,
        region: StartupRegion::Europe,
        spacing_khz: 100,
        stereo: true,
        soft_mute: true,
        antenna: 0,
        auto_af: false,
    };
    backend.enable(&cfg).unwrap();
    assert!(backend.core.scan_state.lock().unwrap().start());

    dev.push_event(Ok(vec![super::events::TAVARUA_EVT_ERROR]));
    for _ in 0..100 {
        if sink
            .lines()
            .iter()
            .any(|line| line == r#"{"type":"search_failed"}"#)
        {
            break;
        }
        thread::sleep(Duration::from_millis(2));
    }

    assert!(!backend.core.scan_state.lock().unwrap().busy());
    assert!(
        sink.lines()
            .iter()
            .any(|line| line == r#"{"type":"search_failed"}"#)
    );
    backend.shutdown();
}

#[test]
fn rtc6226_dqbuf_uses_bounded_kernel_buffer() {
    let dev = FakeV4l2::new();
    dev.max_dqbuf_len.store(128, Ordering::SeqCst);
    dev.push_event(Ok(vec![0x11, 0x22, 0x33]));
    let sink = RecordingEventSink::new();
    let sys = FakeQcomSysOps::direct(dev.clone());
    let backend = V4l2QcomBackend::with_deps(QcomVariant::Rtc6226, dev, sink, sys);

    backend.init().unwrap();
    let mut buffer = [0u8; 256];
    let bytes = backend
        .core
        .read_buffer(&mut buffer, types::TAVARUA_BUF_PS_RDS)
        .unwrap();

    assert_eq!(bytes, 3);
    assert_eq!(&buffer[..bytes], &[0x11, 0x22, 0x33]);
    backend.shutdown();
}

#[test]
fn rtc6226_search_list_decodes_big_endian_offsets_from_band_lower_edge() {
    let dev = FakeV4l2::new();
    dev.push_event(Ok(vec![2, 0x00, 0x01, 0x00, 0x02]));
    let sink = RecordingEventSink::new();
    let sys = FakeQcomSysOps::direct(dev.clone());
    let backend = V4l2QcomBackend::with_deps(QcomVariant::Rtc6226, dev, sink, sys);

    backend.init().unwrap();
    assert_eq!(
        backend.core.extract_search_station_list(),
        vec![87_550, 87_600]
    );
    backend.shutdown();
}

#[test]
fn rtc6226_raw_rssi_maps_to_relative_ui_range_without_signed_wraparound() {
    assert_eq!(super::rtc6226_raw_rssi_to_ui_proxy(0), -110);
    assert_eq!(super::rtc6226_raw_rssi_to_ui_proxy(1), -110);
    assert_eq!(super::rtc6226_raw_rssi_to_ui_proxy(128), -80);
    assert_eq!(super::rtc6226_raw_rssi_to_ui_proxy(255), -50);
    assert_eq!(super::rtc6226_raw_rssi_to_ui_proxy(256), -50);
    assert!(
        (0..=255).all(|raw| {
            let value = super::rtc6226_raw_rssi_to_ui_proxy(raw);
            (-110..=-50).contains(&value)
        }),
        "all raw RSSI values must map monotonically into the UI proxy range"
    );
}
