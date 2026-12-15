# RTC6226 backend audit

## Purpose

This document records the RTC6226-specific hardening work carried on top of the current Rust backend. It is an engineering audit, not a claim that every radio feature has been measured on every device.

The current upstream Rust implementation routes RTC6226 through `V4l2QcomBackend` with `QcomVariant::Rtc6226`. The older C++ implementation was extracted into a dedicated backend in [PR #116](https://github.com/vladislav805/RFM-Radio/pull/116), then the native implementation was migrated to Rust in [PR #118](https://github.com/vladislav805/RFM-Radio/pull/118).

The device-level baseline is real, not hypothetical: RTC6226 support was introduced in [PR #100](https://github.com/vladislav805/RFM-Radio/pull/100), follow-up RDS/stereo fixes were merged in [PR #115](https://github.com/vladislav805/RFM-Radio/pull/115), and the refactored backend was smoke-tested on Sony Xperia 5 IV in [PR #116](https://github.com/vladislav805/RFM-Radio/pull/116).

## RTC6226-specific behavior retained

- Direct V4L2 initialization; no Qualcomm firmware-download bootstrap.
- Startup readiness is probed through `VIDIOC_G_TUNER` rather than depending on a Qualcomm-only ready event.
- The file descriptor is changed to blocking mode before hardware seek, because the public RTC6226 driver returns `-EWOULDBLOCK` for `VIDIOC_S_HW_FREQ_SEEK` on an `O_NONBLOCK` descriptor.
- RTC6226 FIFO reads use the driver's count-as-selector ABI. The implementation first tries `VIDIOC_DQBUF` and falls back to `read(fd, buf, fifo_index)` on `ENOTTY`.
- DQBUF uses a bounded 128-byte staging buffer. This is safe for driver revisions with a 128-byte limit and remains within revisions that allow 256 bytes.
- FIFO index 0 (search list) is DQBUF-only. A POSIX `read(..., count=0)` is a zero-length read, not a usable FIFO selector.
- RTC6226 stereo reception is read from `G_TUNER.rxsubchans`; Qualcomm-only stereo event notifications are not trusted as the primary source.
- The RDS path consumes the driver's PS, RT, raw-RDS, and AF FIFOs. RTC6226 does not receive Qualcomm-only RDS group-mask writes.
- AF payload parsing validates the header, payload size, AF count, and frequency range. An event is discarded when its origin frequency does not match the currently tuned frequency.
- Standard V4L2 audio volume is used with the driver's 0..15 range.
- Transient event FIFO errors (`EINTR`, `EAGAIN`, `EWOULDBLOCK`) are retried while the event thread is active. A fatal FIFO read error disables the backend and emits `disabled`.
- A driver `EVT_ERROR` now releases an active seek/scan state and emits `search_failed`, rather than leaving Android waiting for a success event that will never arrive.

## Control capability policy

| Feature/control | RTC6226 behavior |
| --- | --- |
| Frequency, region, spacing | Implemented through V4L2 tuner state and driver controls |
| Hardware SEEK | Implemented; requires blocking fd |
| Sequential SCAN | Implemented through driver scan events; terminal errors are surfaced |
| Search-list / SCAN_FOR_STRONG | Not enabled; kernel-side bounds risk (see source findings) |
| RDS PS / RT / PI / PTY | Implemented through RTC6226 FIFO payloads |
| AF list | Parsing implemented; kernel accumulator integrity remains a concern |
| Automatic AF switching | Not implemented by this backend |
| Stereo status | Read from `rxsubchans` |
| Volume | Standard V4L2 audio volume, 0..15 |
| Soft mute / de-emphasis / signal threshold | Implemented through supported driver controls |
| Antenna control | Driver accepts the control as a no-op; app skips it |
| Notch filter | Unsupported |
| `AF_JUMP` / auto-AF enable | Driver's `AF_JUMP` is a no-op; enabling auto-AF is reported unsupported |
| `LP_MODE` | Not a true low-power mode; toggles RDS interrupts |
| RSSI | Raw driver value is available; UI calibration is not established by source inspection |

A stale persisted auto-AF or low-power preference must not prevent RTC6226 startup. The backend treats the disabled/default setting as a successful no-op and rejects unsupported enable requests.

## Host regression coverage

The RTC6226 tests cover:

- DQBUF-to-FIFO-read fallback on `ENOTTY`;
- blocking descriptor setup before SEEK;
- stereo status sourced from `rxsubchans`;
- transient and fatal event FIFO errors;
- FIFO 0 search-list handling and invalid FIFO indices;
- driver-reported tuner range/audio-mode mismatch;
- standard volume range and control;
- stale AF events whose origin frequency differs from the current station;
- avoidance of Qualcomm-only ODA group-filter controls;
- rejection/no-op behavior for unsupported RTC6226 controls;
- driver `EVT_ERROR` terminating an active search;
- bounded DQBUF staging.

The command router also has regression tests for malformed numeric/boolean arguments and invalid seek directions. The parser accepts both numeric booleans and the textual `true`/`false` values used by Android preferences.

Run locally:

```sh
(cd fmbin-rs && cargo fmt --check)
(cd fmbin-rs && cargo test --locked)
(cd fmbin-rs && cargo clippy --locked --all-targets -- -D warnings)
./gradlew --no-daemon :app:assembleDebug :app:testDebugUnitTest
```

These host/build checks do not replace radio testing. I could not run a physical-device test from this session during this hardening pass, so the new runtime behavior still needs a device smoke test before a release.
