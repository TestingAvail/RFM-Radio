# RTC6226 source-audit findings

This file records findings from comparing the userspace backend with a public Android Qualcomm
kernel implementation at:

- Kernel repository: `android.googlesource.com/kernel/msm.git`
- Commit: `213a98609ee3f7fbeebec7abf2bd7f20c55767a3`
- File: `drivers/media/radio/rtc6226/radio-rtc6226-common.c`

This is a specific public kernel implementation, not a guarantee about every device kernel.

## Confirmed ABI facts

| Topic | Driver behavior | Userspace implication | Status |
|---|---|---|---|
| Hardware seek | Rejects `VIDIOC_S_HW_FREQ_SEEK` when `O_NONBLOCK` is set | RTC6226 descriptor must be blocking before seek | Driver-source confirmed |
| DQBUF | FIFO selector is `buffer.index`; maximum `buffer.length` is 128 bytes | DQBUF staging buffer must be <=128 | Driver-source confirmed |
| read() | `count` is interpreted as FIFO selector, not byte count; copy length is fixed at 128 | Keep this special ABI behind a closed selector enum | Driver-source confirmed |
| FIFO 0 | Search-list FIFO; ordinary `read(..., count=0)` cannot retrieve it | Use DQBUF for FIFO 0 | Driver-source confirmed |
| Event FIFO | DQBUF/read wait interruptibly for event data | Stop path must interrupt the blocked reader | Driver-source confirmed |
| S_TUNER | Writes MPXCFG audio mode and RADIOSEEKCFG1/2 band limits | Range and stereo mode are both affected by S_TUNER | Driver-source confirmed |
| G_TUNER | Reports range, mono/stereo status and raw RSSI; also unconditionally sets RDS subchannel flag | Only use the stereo flag as actual receive-status evidence; RDS flag is not a reliable lock indicator | Driver-source confirmed |
| G_FREQUENCY | Returns hardware channel frequency using V4L2 frequency multiplier | Validate Hz/kHz conversion against the kernel's TUNE_PARAM/TUNE_STEP_SIZE | Driver-source confirmed |
| RDS_STD | Enables RDS and STC interrupt bits but leaves RDS_EN commented out | RDSON and RDS_STD are separate operations | Driver-source confirmed |
| LP_MODE | Toggles RDS interrupt enable only | Must not be presented as a tuner power mode | Driver-source confirmed |
| SIGNAL_TH | Divides input by four and writes the RSSI threshold field | Values passed by userspace must be in the driver's expected units | Driver-source confirmed |
| AF_JUMP / ANTENNA | Accepted as no-op in this implementation | Do not advertise as functional | Driver-source confirmed |
| RDSGROUP controls | May turn RDS on, but do not implement Qualcomm-style group filtering | Skip Qualcomm-only group configuration | Driver-source confirmed |
| SOFT_MUTE | Sets/clears the soft-mute disable bit | Boolean mapping is implemented by the driver | Driver-source confirmed |
| AUDIO_MUTE | Value 1 clears DIS_MUTE; other values set DIS_MUTE | The backend's 0=unmute / non-1=mute mapping is consistent | Driver-source confirmed |
| AUDIO_VOLUME | Values above 15 are replaced with 8 in this driver | If volume is ever exposed, clamp to 0..15 before ioctl | Driver-source confirmed |

## Newly identified risks / follow-up candidates

### R6226-001 — RSSI signed conversion may be semantically wrong

- Current userspace helper: `radio/rmssi.rs::decode_rmssi` reinterprets the low byte as signed i8.
- Kernel source: `G_TUNER` documents signal as raw `0..0xff`, with min worst / max best, and assigns
  `RSSI & RSSI_RSSI` directly to `tuner.signal`.
- Risk: converting values >=128 into negative numbers may be incompatible with the driver's raw
  dBuV-like scale and may make signal threshold/UI interpretation misleading.
- Classification: **driver-source confirmed raw representation; userspace unit mapping unresolved**.
- No blind conversion change should be made. First trace the Android/UI RMSSI contract and compare
  other backends, then use device measurements or vendor calibration to define a mapping.

### R6226-002 — S_TUNER range update is not verified by readback

- Userspace currently trusts a successful `VIDIOC_S_TUNER` and updates its cached region.
- The inspected kernel handler writes MPXCFG, RADIOSEEKCFG1 and RADIOSEEKCFG2 sequentially.
- In this kernel source, the return value is overwritten by later register writes; an earlier
  write failure can be hidden by a later successful write.
- Risk: the ioctl may report success even if only part of the tuner range/audio configuration was
  applied.
- Important limitation: in the inspected source, G_TUNER refreshes RSSI but obtains range and
  audmode from the driver's cached register shadow. Therefore S_TUNER -> G_TUNER is only a
  driver-state consistency check; it does **not** prove the RF register writes reached the chip.
- Research-branch change: userspace now verifies the driver's reported range and audmode before
  updating its own cached region. A mock covers a stale/mismatched report.
- Classification: **driver-source confirmed implementation hazard; readback is not hardware proof**.
- Do not claim this detects a partial I2C register write. Confirming that would require a driver
  fix/readback of the actual registers or hardware/kernel instrumentation.

### R6226-003 — S_CTRL BAND also hides partial register-write failure

- The kernel handler writes RADIOSEEKCFG1 and RADIOSEEKCFG2 and overwrites `retval` with the second
  write result.
- The current backend uses S_TUNER for range configuration, not the private BAND control.
- Classification: **driver-source confirmed; not currently the selected userspace path**.
- Keep as kernel behavior note; do not add a redundant BAND ioctl.

### R6226-004 — G_TUNER RDS flag is not evidence of an RDS station

- The inspected driver unconditionally ORs `V4L2_TUNER_SUB_RDS` into `rxsubchans`.
- Classification: **driver-source confirmed**.
- Never use `rxsubchans & V4L2_TUNER_SUB_RDS` as proof that a station is broadcasting decodable RDS.

### R6226-005 — Driver-side RSSI threshold validation contains a suspicious condition

- The inspected helper uses `if (rssi < MIN_RSSI && rssi > MAX_RSSI)`, which cannot be true when
  `MIN_RSSI <= MAX_RSSI`.
- It then divides the supplied threshold by four and writes it into the register field.
- Classification: **driver-source confirmed apparent kernel bug; exact constants and impact require header review**.
- Userspace should validate its own values and must not rely on the kernel to reject out-of-range
  thresholds. Verify the min/max constants in the matching `radio-rtc6226.h` before proposing any
  range clamp.

### R6226-006 — S_TUNER index handling is permissive

- The inspected handler returns success for a nonzero tuner index via its `done` path rather than
  explicitly returning `-EINVAL`.
- Current userspace always sends index 0.
- Classification: **driver-source confirmed; no current bug if index remains fixed at zero**.
- Keep the index fixed and test that the mock sees zero.

## Tests to add before promoting code

1. Record full `V4l2Tuner` passed to S_TUNER; assert tuner index, radio type, range and audmode.
2. Mock G_TUNER readback with correct, stale, partially updated and malformed range values.
3. Inject S_TUNER failure and verify cached region is not advanced.
4. Inject partial-range behavior (simulated success with wrong readback) and verify backend reports
   a failure instead of silently claiming the requested region.
5. Test G_TUNER signal values 0, 1, 127, 128, 254 and 255 through the entire metric path.
6. Test that the RDS subchannel flag is not used as RDS lock/availability evidence.
7. Test threshold boundary values and reject negative/too-large values in userspace.
8. Test all mute/soft-mute/volume control mappings with exact values and recorded ioctl calls.

## Important caution

The public driver source has implementation quirks and bugs. Userspace can defend against some of
them (range readback, input validation, not advertising no-op controls), but cannot repair RF
calibration, chip register programming, or kernel-side races from this repository alone.


### R6226-007 — Backend volume command was silently a no-op

- The RTC6226 kernel driver implements `V4L2_CID_AUDIO_VOLUME` and stores a 0..15 value in MPXCFG.
- The backend trait's default `set_volume` returns success without doing anything, and the Qualcomm
  V4L2 backend previously inherited that default.
- Risk: protocol callers could receive success while RTC6226 hardware volume was unchanged.
- Research-branch change: RTC6226 now writes the standard V4L2 audio-volume control and rejects
  values outside 0..15. Legacy Iris behavior is deliberately unchanged.
- Host regression test records writes for 0 and 15 and verifies -1 and 16 are rejected.
- Classification: **driver-source confirmed + host-test added; CI result pending**.


### R6226-008 — Transient event FIFO errors could permanently stop the reader

- The RTC6226 driver waits interruptibly for data in the event FIFO and returns `-EINTR` when
  interrupted. Other kernel revisions or transport paths may also surface `EAGAIN` /
  `EWOULDBLOCK`.
- The old event loop treated every read error as terminal, even when the backend was still enabled.
  A transient signal could therefore stop all future event, tune, stereo and RDS notifications.
- Research-branch change: retry transient `EINTR`, `EAGAIN`, and `EWOULDBLOCK` while the thread is
  meant to run, with a short bounded sleep to avoid a hot loop. Fatal FIFO errors now reset scan
  state, mark the backend disabled, clear the direct-init marker, and notify the app.
- A zero-length dequeue also yields briefly rather than spinning.
- Host regression tests inject transient errors before RADIO_READY and inject a fatal EIO after
  startup.
- Classification: **host-test verified when CI completes; driver-source confirmed interruptible
  wait behavior**.

### R6226-009 — ODA event attempted a Qualcomm-only control on RTC6226

- The shared event dispatcher previously sent `V4L2_CTRL_RDS_GROUP_MASK` after NEW_ODA for both
  Iris and RTC6226.
- The inspected RTC6226 kernel implementation treats Qualcomm RDS group filtering controls as
  no-ops / unsupported functionality.
- Research-branch change: retain the control for Iris only; RTC6226 logs that group filtering is not
  implemented.
- Host regression test injects NEW_ODA followed by a TUNE_SUCC sentinel and asserts that no
  Qualcomm group-mask control was sent.
- Classification: **driver-source confirmed + host regression test**.

### R6226-010 — Malformed numeric commands silently became valid defaults

- The command router's integer helper previously substituted fallback values on parse failure.
  Examples included malformed frequency becoming zero, malformed direction becoming forward,
  malformed stereo/AF flags becoming false, and malformed volume becoming the maximum.
- This could make an invalid IPC request mutate tuner state while returning a normal backend result.
- Research-branch change: numeric arguments now fail with `ERR_IVD_CFG` when they cannot be parsed;
  boolean arguments accept `0/1` and `false/true`; seek/jump directions accept only -1 or 1;
  power mode accepts `low/high`, `normal`, and boolean preference values.
- Host router tests cover malformed values and verify valid numeric input still reaches backend
  lookup. Valid command syntax is unchanged.
- Classification: **host-test verified when CI completes**.

### R6226-011 — RDS AF payload accepted impossible frequencies

- The AF parser previously cast little-endian u32 values directly to i32, allowing large malformed
  values to wrap negative and out-of-band values to be published in radio state.
- Research-branch change: reject current and AF frequencies outside 65,000..108,000 kHz and reject
  u32 values that cannot be represented as i32. The accepted range spans all application FM
  profiles, including the experimental OIRT profile.
- Host tests cover valid values, zero, out-of-range values and u32 overflow/wrap cases.
- Classification: **static inference + host regression test**. The allowed FM envelope is an
  application-level sanity bound, not a claim that every chip can tune the entire interval.


### R6226-012 — Kernel SCAN_FOR_STRONG search-list writer has no visible 20-entry bound check

- The RTC6226 header defines `rtc6226_srch_list_compl` as one count byte plus exactly 20 two-byte
  relative-frequency entries.
- The inspected kernel writer uses `index = num_stations_found` and writes
  `rel_freq[index]`, then increments the count, without a visible `index < 20` check in that
  function.
- Risk: if SCAN_FOR_STRONG finds more than 20 stations, the kernel may write beyond the structure.
  This is a kernel-side memory-safety concern, not fixable in this userspace repository.
- Current userspace does not enable SCAN_FOR_STRONG as its normal search path. Keep that mode
  disabled unless the kernel is fixed or the maximum station count is proven bounded elsewhere.
- The parser now rejects a declared count above 20 and rejects truncated payloads rather than
  silently returning a partial list.
- Classification: **driver-source confirmed apparent kernel bounds bug; userspace parser host-test
  hardened; hardware/kernel validation still required**.

### R6226-013 — AF FIFO payload carries the station frequency it belongs to

- The kernel AF event header contains a little-endian tuned-frequency field, PI, AF count and
  frequency data. That origin frequency is part of the ABI, not decorative metadata.
- The previous userspace event handler discarded the origin frequency and published every parsed
  AF list. A delayed AF FIFO entry could therefore be applied after the tuner had moved to another
  station.
- Research-branch change: compare the AF payload's origin frequency with the currently reported
  tuner frequency and ignore stale lists. Invalid/stale payloads no longer clear the currently
  published AF list.
- Host regression test injects an AF list for a different station and confirms it is not published.
- Classification: **driver-source confirmed + host regression test**.


#### AF empty-list semantics clarification

- The RTC6226 kernel can emit an AF event with `af_size == 0` when a newly decoded AF set contains
  no valid entries but differs from the previous list.
- The parser now accepts a 7-byte AF header with a valid current frequency and count zero as a valid
  empty list. This clears the old AF list. Malformed or stale events are ignored and do not clear it.
- A host parser test covers the valid empty-list case.


### R6226-014 — Kernel AF accumulator appears not to reset its entry count per station

- In the inspected public driver, the AF count-code path resets `af_info2.inval_freq_cnt`,
  `af_info2.cnt` and `af_info2.orig_freq_khz`, then stores the new PI. It does not reset
  `af_info2.size` before appending the next station's AF entries.
- The AF writer later copies `af_info2.size` entries into the published event. The separate PI
  update helper changes `radio->pi`, but the inspected code does not reset the AF accumulator there.
- Risk: after changing stations, the AF FIFO can contain entries accumulated for the previous
  station, even though the event header reports the new station frequency and PI. The userspace
  origin-frequency check cannot detect this case.
- Classification: **driver-source confirmed apparent state-reset bug; real-world impact depends on
  the exact kernel revision and AF reception sequence**.
- Do not claim RTC6226 AF lists are trustworthy solely because their header frequency matches.
  A safe userspace correction would require comparing the AF event PI against a separately verified
  current PI and/or fixing the kernel driver's AF accumulator reset. Until then, AF list quality is
  hardware/kernel-validation required.
- Source: `radio-rtc6226-common.c::rtc6226_update_af_list` and `rtc6226_pi_check`.
