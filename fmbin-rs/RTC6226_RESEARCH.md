# RTC6226 research ledger (no-hardware phase)

> Status: exploratory work only. Nothing in this document is a claim of successful RF reception.
> Hardware validation is unavailable in the current phase. Keep this branch separate from any
> pull-request candidate until each change has been classified and reviewed.

## Scope and guardrails

- Preserve the pre-existing working behavior as the regression baseline.
- Keep RTC6226 as a distinct detected backend (\`BackendKind::V4l2Rtc6226\`).
- Shared Qualcomm V4L2 transport code is acceptable only where behavior is demonstrably shared;
  RTC6226-specific ABI rules must remain explicit.
- Keep OIRT experiments in this research branch only. Do not include OIRT range/raster/UI changes
  in the current PR candidate until a device-based test plan can be completed.
- Do not infer RF correctness from device open, tuner enable, changing frequency, audible noise,
  or successful ioctl return values.
- Label every finding as one of: **driver-source confirmed**, **host-test verified**,
  **static inference**, **hardware required**, or **unknown**.

## Baseline and branch provenance

- Repository: \`TestingAvail/RFM-Radio\`
- Research branch: \`rtc6226-research-lab\`
- Starting commit: \`ec7967e93a46bb97d3c401d90632b7444fa033d8\`
- Upstream baseline used by the earlier candidate: \`9e1c14e103e2b44dfa39febe9411f843a5777b3d\`
- This branch inherits earlier RTC6226 and OIRT experiments. It is not a PR branch.

## Evidence sources

1. The Linux RTC6226 kernel driver is the practical reference for the userspace ABI:
   \`radio-rtc6226-common.c\` and its associated header in the target device kernel tree.
2. Linux V4L2 UAPI headers are the reference for generic ioctl structures and command numbers.
3. The app/backend source and host mocks define what this repository currently assumes.
4. An official public RTC6226 silicon datasheet has not been located. Register-level behavior,
   analog performance, calibration and undocumented silicon details remain unverified.

When possible, pin the exact kernel repository, commit, file path and line range in follow-up
findings. A driver implementation is evidence of that driver's behavior, not proof that every
RTC6226 board or kernel fork behaves identically.

## Existing RTC6226 host-test coverage

The current \`v4l2_qcom/tests.rs\` contains focused fake-device tests for:

- RTC6226 FIFO read fallback after \`VIDIOC_DQBUF = ENOTTY\`.
- Clearing \`O_NONBLOCK\` for the RTC6226 open descriptor.
- RTC6226 RDS setup and avoiding selected Qualcomm-only no-op controls.
- Reporting stereo from \`G_TUNER.rxsubchans\`, rather than event notifications.
- Unsupported antenna/notch controls and other unsupported control behavior.
- DQBUF's 128-byte buffer ceiling.
- FIFO 0/search-list decoding and rejection of unsupported selectors.
- Big-endian 50 kHz search-list offsets relative to the configured lower band edge.
- Existing OIRT routing/raster restrictions (research only; not PR acceptance evidence).

These tests exercise userspace logic against a fake V4L2 device. They do not prove that the real
kernel driver, hardware, antenna path, RF front end, audio route, or RDS decoder works.

## No-device test matrix

| Area | No-device verification possible | Required evidence / test |
|---|---|---|
| Generic V4L2 ABI | Yes | Rust layout assertions vs NDK headers for armv7 and arm64; ioctl numbers and offsets |
| RTC6226 DQBUF | Yes | 128-byte accepted; 129/256 rejected by mock; exact errno behavior |
| FIFO selector ABI | Yes | Closed enum, selectors 0/1/2/3/4/5/11/12; invalid values rejected |
| FIFO payload parsing | Yes | Empty, minimum, maximum, truncated, oversized, malformed and endian fixtures |
| Search-list payload | Yes | Count bounds, big-endian offsets, overflow, lower-edge arithmetic |
| AF payload | Yes | Header length, little-endian entries, count bounds, duplicate/zero/out-of-range entries |
| Event decoding | Yes | Every known event, unknown event, short packet, malformed payload |
| RDS | Yes | Existing parser fixtures, invalid blocks, group variants, partial groups, text encodings |
| ioctl sequencing | Yes | Recorded call order for open/enable/disable/close and rollback paths |
| Controls | Yes | Every control's value mapping, unsupported behavior, errno propagation |
| Frequency conversion | Yes | Hz/kHz boundaries, overflow, exact conversion round trips |
| Seek/scan state machine | Yes | Direction, cancellation, terminal events, timeout, duplicate completion |
| Thread lifecycle | Yes | Stop while blocked, repeated stop, spawn failure, interruption, join and descriptor close |
| File descriptor flags | Yes | Preserve unrelated flags; clear nonblocking only where required; restoration/close behavior |
| Error handling | Yes | EINTR/EAGAIN/EWOULDBLOCK/ENOTTY/EINVAL/EIO/EBADF and unexpected errno |
| Android protocol | Yes | Command validation, response framing, state patches, subprocess termination |
| Backend detection | Yes | Positive and negative capability fixtures; RTC6226 must not be misclassified as generic Iris |
| Build/toolchain | Yes | cargo fmt, tests, clippy, armv7 and arm64 builds, Android debug APK |
| RF sensitivity / tuning | No | Real RF source, calibrated attenuation and frequency counter/reference |
| Audio quality / stereo | No | Known RF modulation and audio loopback/measurement |
| RDS reception quality | No | Known RDS generator/station and captured raw groups |
| AF switching quality | No | Controlled multi-frequency test setup |
| Antenna / RF front end | No | Physical antenna and repeatable field or conducted test |
| Thermal / long-duration stability | No | Device soak test and kernel/app logs |

## High-priority static audit queue

### P0 — ABI and memory safety

- Verify every \`repr(C)\` structure against the exact NDK headers on both 32-bit and 64-bit.
- Verify ioctl direction, type, number and encoded structure size for every ioctl used.
- Check every \`bytesused\`, count and payload length before slicing or indexing.
- Check integer conversions between \`usize\`, \`u32\`, \`i32\`, Hz and kHz.
- Verify the RTC6226 128-byte staging buffer is used for every DQBUF call, not only the event FIFO.
- Verify the unusual RTC6226 \`read(fd, buffer, fifo_selector)\` contract is isolated from POSIX
  \`read(fd, buffer, byte_count)\` and cannot be called with arbitrary selectors.
- Ensure FIFO 0 is DQBUF-only; a zero-count POSIX read must never be treated as data retrieval.

### P0 — lifecycle, blocking and cancellation

- Trace all paths from device open to close, including every partial initialization failure.
- Verify RTC6226's blocking seek requirement is compatible with descriptor flags and thread model.
- Verify event-thread shutdown cannot close the descriptor while a blocking read/ioctl is active.
- Check signal interruption semantics on Android/Linux and whether the target driver restarts syscalls.
- Check lock ordering across event thread, scan state, storage, and descriptor lifecycle.
- Check repeated enable/disable/shutdown and failures after each initialization step.
- Ensure thread-spawn failure restores all state and closes the descriptor.

### P1 — control semantics

- Build a control inventory: ID, accepted values, get/set support, actual driver effect, no-op status,
  errno on unsupported operation, and app-facing capability.
- Ensure a successful no-op is not represented as a real feature.
- Verify startup preferences from other tuner models cannot make RTC6226 initialization fail.
- Verify rollback if any required control fails halfway through setup.
- Verify optional controls fail softly only when the feature is explicitly optional.

### P1 — events, RDS and lists

- Enumerate every RTC6226 FIFO and event ID against the exact kernel source.
- Validate all payload lengths before parser invocation.
- Confirm byte order independently for each payload structure; do not assume one common endian.
- Exercise unknown and future event IDs without panics or event-thread termination.
- Test malformed RDS blocks, invalid group versions, partial group assembly and repeated data.
- Confirm AF/search-list parser limits cannot cause allocation spikes or integer overflow.

### P1 — state machine and app protocol

- Check command router argument count/range handling and consistent error codes.
- Check backend state after every failed command; failed commands must not silently mutate cached state.
- Check seek/search cancellation races and duplicate terminal notifications.
- Check protocol output remains valid JSON and stdout contains no diagnostics.
- Check Android restart/reconnect after backend process failure.

### P2 — metrics and RF-dependent semantics

- Separate raw kernel values from app-facing units and calibration.
- Keep RSSI conversion explicitly provisional until measured on hardware.
- Do not infer signal quality, sensitivity, stereo separation or audio quality from successful reads.
- Document whether a metric is unsupported, raw, derived, or calibrated.

## Required fake-device improvements

The current fake V4L2 device should be extended incrementally to record and inject:

- Every ioctl call and its complete input structure.
- \`set_tuner\` range/audio mode, \`set_frequency\` values and \`hw_freq_seek\` parameters.
- Per-operation failures, including failure on the Nth call.
- DQBUF return lengths, bytesused overflow and exact errno.
- FIFO read selector, destination size, returned length and exact errno.
- Descriptor open flags, flag mutation failures and close count.
- Event queue blocking, wakeup, interruption and spurious wakeups.
- Thread spawn failure and deterministic event-thread termination.

Prefer deterministic tests with barriers/condition variables over sleeps. Any timing-based test must
have a bounded timeout and explain why it cannot be made event-driven.

## Hardware-only acceptance checklist (deferred)

Do not mark these complete in the no-device phase:

- Confirm actual tuner identity and kernel driver version.
- Tune a known calibrated RF frequency and independently measure frequency error.
- Verify sensitivity with a calibrated RF generator and stepped attenuation.
- Verify seek stop frequency, direction, wrap, threshold and dwell with a known station grid.
- Verify mono/stereo switching and stereo indication with controlled modulation.
- Verify audio routing, mute, soft mute and volume with loopback measurements.
- Verify RDS PS/RT/PTY/CT/AF and raw group error behavior using a known RDS source.
- Verify AF switching across controlled frequencies.
- Run repeated enable/disable and long-duration soak tests while collecting logcat and kernel logs.
- Repeat on each supported device/kernel combination.

OIRT-specific reception, 30 kHz raster accuracy, OIRT seek/scan and OIRT RDS must be tested separately
and remain excluded from the current PR candidate until that test is possible.

## PR promotion rules

A change can move from this branch to a PR candidate only when:

1. The finding is reproducible or supported by a precise kernel/UAPI reference.
2. A host regression test exists where the behavior is testable without hardware.
3. The change does not regress the previously working behavior in existing tests.
4. Unsupported or uncalibrated behavior is not presented as supported.
5. The diff is isolated from OIRT experiments and unrelated backend refactors.
6. Hardware-dependent claims are explicitly deferred rather than implied by CI success.
