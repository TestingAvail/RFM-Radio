# RTC6226 backend audit

## Scope

This document records the RTC6226-specific hardening applied to the current Rust backend. It is an engineering audit, not a claim that every radio feature has been measured on every device.

The current upstream Rust implementation routes RTC6226 through `V4l2QcomBackend` with `QcomVariant::Rtc6226`. The earlier C++ implementation was extracted into a dedicated backend in [PR #116](https://github.com/vladislav805/RFM-Radio/pull/116), and the native layer was subsequently migrated to Rust in [PR #118](https://github.com/vladislav805/RFM-Radio/pull/118).

The device-level baseline is real: RTC6226 support was introduced in [PR #100](https://github.com/vladislav805/RFM-Radio/pull/100), RDS/stereo follow-up fixes were merged in [PR #115](https://github.com/vladislav805/RFM-Radio/pull/115), and the refactored backend was smoke-tested on Sony Xperia 5 IV in [PR #116](https://github.com/vladislav805/RFM-Radio/pull/116).

## Implemented and hardened behavior

- Direct V4L2 initialization; no Qualcomm firmware-download bootstrap.
- Startup readiness is probed through `VIDIOC_G_TUNER` rather than depending on a Qualcomm-only ready event.
- The file descriptor is changed to blocking mode before hardware seek, because the public RTC6226 driver returns `-EWOULDBLOCK` for `VIDIOC_S_HW_FREQ_SEEK` on an `O_NONBLOCK` descriptor.
- RTC6226 FIFO reads use the driver's count-as-selector ABI. The implementation first tries `VIDIOC_DQBUF` and falls back to `read(fd, buf, fifo_index)` on `ENOTTY`.
- DQBUF uses a bounded 128-byte staging buffer. This is safe for driver revisions with a 128-byte limit and remains within revisions that allow 256 bytes.
- FIFO index 0 (search list) is DQBUF-only. A POSIX `read(..., count=0)` is a zero-length read, not a usable FIFO selector.
- RTC6226 stereo reception is read from `G_TUNER.rxsubchans`; Qualcomm-only stereo event notifications are not trusted as the primary source.
- The RDS path consumes the driver's PS, RT, raw-RDS, and AF FIFOs. RTC6226 does not receive Qualcomm-only RDS group-mask writes.
- AF payload parsing validates the header, payload size, AF count, signed conversion, and the 76–108 MHz range supported by the app. A valid empty AF list is accepted. An event is discarded when its origin frequency does not match the currently tuned frequency.
- Standard V4L2 audio volume is used with the driver's 0..15 range.
- Transient event FIFO errors (`EINTR`, `EAGAIN`, `EWOULDBLOCK`) are retried while the event thread is active. A fatal FIFO read error disables the backend and emits `disabled`.
- A driver `EVT_ERROR` now releases an active seek/scan state and emits `search_failed`, rather than leaving Android waiting for a success event that will never arrive.
- Numeric and boolean command arguments are parsed strictly; malformed values no longer silently become defaults. Textual `true`/`false` remains accepted for Android preferences.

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
| Antenna control | ABI command is exposed and sent best-effort; inspected Sony driver accepts it as a no-op |
| Notch filter / spur rejection | Unsupported in the inspected RTC6226 driver |
| `AF_JUMP` / auto-AF enable | ABI command is exposed and sent best-effort; inspected Sony driver accepts it as a no-op |
| `LP_MODE` | Supported as background RDS-interrupt reduction; toggles `RDSIRQEN`, not tuner power |
| RSSI | Raw driver value is available; UI calibration is not established by source inspection |

A stale persisted notch preference must not be sent to RTC6226. The Iris notch control is not implemented by the RTC6226 driver; the similarly named RTC6226 spur controls are declared but not handled by the inspected `vidioc_s_ctrl` implementation. The app's recording PCM path is not inline with Xperia's direct HAL playback, so a filter there would not affect live listening. Do not write undocumented tuner registers or claim a software workaround. `LP_MODE` is exposed with an RTC6226-specific label as background RDS-interrupt reduction: it clears `RDSIRQEN` but leaves RDS decoding enabled; it may reduce host wakeups, but tuner-current savings are unverified. Antenna, Auto AF, and soft-mute are optional commands: startup attempts them, but a rejected optional control must not prevent radio reception.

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
- valid empty AF lists and rejection of wrapped/out-of-range AF frequencies;
- avoidance of Qualcomm-only ODA group-filter controls;
- dispatch and best-effort handling for RTC6226 antenna / Auto AF controls, plus rejection of controls with no RTC6226 implementation;
- driver `EVT_ERROR` terminating an active search;
- bounded DQBUF staging;
- rejection of malformed or truncated search-list payloads.

Run locally:

```sh
(cd fmbin-rs && cargo fmt --check)
(cd fmbin-rs && cargo test --locked)
(cd fmbin-rs && cargo clippy --locked --all-targets -- -D warnings)
./gradlew --no-daemon :app:assembleDebug :app:testDebugUnitTest
```

These host/build checks do not replace radio testing. I could not run a physical-device test from this session during this hardening pass, so the new runtime behavior still needs a device smoke test before a release.


## Expanded audit of inherited Qualcomm private controls

The RTC6226 private-control enum contains identifiers that are also found in the Qualcomm FM/Iris control namespace. They must not be treated as implemented RTC6226 features merely because the enum lists them.

The public RTC6226 `vidioc_s_ctrl` implementation was compared across the Android common driver and downstream OnePlus, Sony, Xiaomi and Samsung-derived kernel trees. The relevant control switch:
- performs register writes for supported RTC6226 controls;
- explicitly returns success without action for several placeholder/no-op controls (including `ANTENNA`, `AF_JUMP`, and `SPUR_FREQ_RMSSI`);
- returns `-EINVAL` for unhandled control IDs.

The Sony Qualcomm Iris driver provides a useful contrast: it implements `SET_NOTCH_FILTER` as a one-byte Iris HCI receive-control command; `HLSI` through the Iris receive-configuration HCI path; interference low/high thresholds and SINR thresholds through an Iris channel-detection-threshold structure; and spur rejection through a staged table of frequency, enable flag and RMSSI threshold written with the Iris `CKK_SPUR` default-data mode. Those are Iris firmware commands, not RTC6226 I2C controls.

| Control family | RTC6226 backend policy | Finding |
|---|---|---|
| `IOVERC`, `INTDET`, `MPX_DCC`, `RSSI_DELTA`, `HLSI` | Do not expose/send | Declared in header, no RTC6226 implementation found; semantics for some remain undocumented. |
| `SET_NOTCH_FILTER` | Unsupported; hide preference | Explicitly within IRIS-specific header range; RTC6226 driver rejects it. Iris implementation uses HCI, not RTC6226 I2C. |
| `INTF_LOW_THRESHOLD`, `INTF_HIGH_THRESHOLD` | Do not expose/send | Iris channel-detection thresholds; no RTC6226 handler. Not equivalent to `INTDET`. |
| `SINR_THRESHOLD`, `SINR_SAMPLES`, `VALID_CHANNEL` | Do not expose/send | Iris channel-validity algorithm; no RTC6226 handler. |
| `SPUR_FREQ`, `SPUR_SELECTION`, `UPDATE_SPUR_TABLE` | Do not expose/send | Iris spur-table staging/commit implementation does not exist in inspected RTC6226 driver. |
| `SPUR_FREQ_RMSSI` | Do not expose/send | RTC6226 switch has an empty case: success does not mean the value is stored or applied. |
| `AF_JUMP`, `ANTENNA` | Existing best-effort ABI policy retained | The inspected RTC6226 driver accepts these as no-ops; per-device effect remains unverified. |

The audit does not prove that the RTC6226 chip has no internal interference rejection. It proves only that no public RTC6226 driver/register implementation for these controls was found. Do not port Iris HCI opcodes, Iris spur-table payloads, or guessed register writes into the RTC6226 backend. See [RTC6226_SOURCE_FINDINGS.md](RTC6226_SOURCE_FINDINGS.md) for the control-by-control source audit and references.


A related legacy Qualcomm Tavarua driver uses `MPX_DCC` as a measured signed MPX DC-component value for channel validation (including comparison of current and adjacent channels), read through its own XFR/peek-poke interface. That is a diagnostic/validity measurement in a different driver architecture, not evidence of an RTC6226 notch/DC-cancellation control. The RTC6226 `MPX_DCC` ID remains unimplemented in the inspected RTC6226 driver. `IOVERC` and `INTDET` remain unresolved.
