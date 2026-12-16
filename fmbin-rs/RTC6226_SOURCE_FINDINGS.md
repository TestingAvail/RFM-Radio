# RTC6226 kernel source findings

## Scope and source variants

This audit uses publicly available Android kernel implementations of the Richwave RTC6226 V4L2 driver as ABI evidence. It does not have the exact kernel source/build configuration for every RTC6226 device. Driver revisions differ in details (including FIFO buffer capacity), so source-derived observations are classified as risks or compatibility constraints rather than universal silicon facts.

Primary references:

- [RTC6226 common driver, kernel/msm commit 7234d852](https://android.googlesource.com/kernel/msm/+/7234d8527f6dfeb3e828c1e53e4b11a18d1aabe2/drivers/media/radio/rtc6226/radio-rtc6226-common.c)
- [RTC6226 header in an Android kernel-modules tree](https://android.googleid.googlesource.com/kernel/msm-modules/bt/+/refs/heads/android-msm-eos-5.15-tm-wear-kr3-pixel-watch/rtc6226/radio-rtc6226.h)
- [RTC6226 common driver revision with 128-byte DQBUF check](https://android.googlesource.com/kernel/msm/+/b12578d7731ada3b0477db98b1257e4fa537b97b/drivers/media/radio/rtc6226/radio-rtc6226-common.c)
- [Sony SM8450 kernel RTC6226 driver (Xperia 1 IV / 5 IV family, lineage-24.0 branch)](https://github.com/sony-nagara/android_kernel_sony_sm8450/tree/lineage-24.0/drivers/media/radio/rtc6226)

## Confirmed ABI/driver behavior

### SEEK requires a blocking descriptor

The driver checks `file->f_flags & O_NONBLOCK` and returns `-EWOULDBLOCK` before starting hardware seek. The RTC6226 backend therefore clears `O_NONBLOCK` after opening the device and before starting its event thread. This is a required compatibility step, not an optimization.

### FIFO 0 is not a normal read selector

The driver overloads the `read()` count argument as a FIFO selector. FIFO 0 is the search-list FIFO, but a zero-length POSIX read returns immediately without reading data. Search-list access must use DQBUF. Other FIFO selectors use the driver's special read ABI.

### DQBUF buffer length is bounded

The audited driver revision rejects DQBUF lengths above `STD_BUF_SIZE`; one public revision explicitly logs/rejects lengths above 128 bytes. Other public headers expose a 256-byte standard FIFO buffer. A 128-byte DQBUF staging buffer is conservative across these variants and avoids asking a 128-byte driver to copy into a larger userspace request.

### LP_MODE is an interrupt control

In the common driver, `LP_MODE=1` clears `SYSCFG_CSR0_RDSIRQEN`; `LP_MODE=0` sets it. It does not call the power-down path. The app must not describe this control as actual tuner low-power operation. It is nevertheless a usable background interrupt-throttling control: keep it available under an RTC6226-specific label, explain that RDS text updates may pause, and do not claim measured tuner-current savings.

### Controls whose effects depend on the kernel driver

The inspected public control switch recognizes `ANTENNA` and `AF_JUMP` but groups them into a no-op success branch. The Sony SM8450 kernel source also has this exact behavior. This confirms that the ABI exposes these controls; it does not prove that every kernel implementation performs the requested hardware action. The app exposes and sends the controls rather than treating a no-op implementation in one public driver as proof that the RTC6226 feature is absent. On the inspected Sony kernel source, however, the ioctl returns success without changing antenna or enabling automatic AF. Actual effect on a stock device must be confirmed against that device's running kernel.

The RDS group mask/proc/data-buffer controls do not implement Qualcomm's filter semantics in the inspected implementation, so the RTC6226 backend must not rely on them for Qualcomm-style group filtering. `RDS_STD` enables RDS/STC interrupts but does not select distinct RDS-vs-RBDS decoding behavior in the inspected implementation.

### Signal and stereo fields

`G_TUNER` returns the driver's RSSI register as a raw 0..255 value and reports stereo through `rxsubchans`. The driver comment describes RSSI as a raw register range, not a calibrated negative dBm value. The app maps the unsigned raw 0..255 value to a relative signal-bar proxy; this is not a calibrated dBm/dBµV measurement.

## Open kernel-side risks

### Search-list writer has no visible 20-entry bound check

The public header defines:

`struct rtc6226_srch_list_compl { u8 num_stations_found; struct rtc6226_rel_freq rel_freq[20]; }`

The inspected `rtc6226_update_search_list()` uses `num_stations_found` directly as the `rel_freq[]` index, writes two bytes, and increments the count without a visible capacity check. The userspace parser cannot prevent an out-of-bounds kernel write. Do not enable `SCAN_FOR_STRONG` or expose this search-list mode unless the kernel driver is fixed or the exact device kernel is proven safe.

### AF accumulator may retain entries across stations

In `rtc6226_update_af_list()`, the AF count-code path resets `inval_freq_cnt`, `cnt`, and `orig_freq_khz`, then updates `pi`; it does not visibly reset `af_info2.size`. `rtc6226_pi_check()` updates `radio->pi` without visibly resetting the AF accumulator. The userspace event includes origin frequency and PI, and the backend rejects an origin-frequency mismatch, but this cannot prove that the kernel did not combine stale AF entries and label them with the new station metadata.

Consequently, AF FIFO parsing is implemented, but AF list correctness across station/PI changes is not established. Treat the AF list as provisional until tested against multiple stations with distinct PI codes or corrected in the kernel driver.

### SEEK/SCAN error completion

The driver can emit `RTC6226_EVT_ERROR` on seek/scan failure or timeout. The userspace event loop now resets active scan state and emits `search_failed` when this event interrupts an active operation. This prevents a stale busy state or a UI operation waiting indefinitely for normal completion.

## What this means for the app

- The RTC6226 path has real-device history and should not be described as untested from scratch.
- Host tests validate userspace ABI handling and error-state transitions, not RF sensitivity, audio quality, RDS reception in weak-signal conditions, or exact RSSI calibration.
- AF list extraction is not the same feature as automatic AF station switching.
- `LP_MODE` is not a tuner power-down implementation. The Android preference may expose it as background RDS-interrupt reduction, with a clear warning that RDS text updates may pause and that tuner-current savings are unverified.
- The kernel search-list overflow and AF accumulator concerns are driver-side risks; userspace must not claim to have fixed them.


### Notch filter control is not an RTC6226 capability in the inspected ABI

- The public RTC6226 header declares `V4L2_CID_PRIVATE_RTC6226_SET_NOTCH_FILTER` at private control offset `0x28`.
- The same header labels the range from offset `0x1e` through `0x28` as controls specific to IRIS. The notch identifier is the last control in that IRIS-specific range.
- The inspected RTC6226 `vidioc_s_ctrl` switch has no `SET_NOTCH_FILTER` case; unrecognized controls reach the default branch and return `-EINVAL`.
- The RTC6226 backend must therefore report notch filtering as unsupported and must not send this control. A matching numeric control ID or enum declaration is not evidence that the RTC6226 driver implements it.
- This is a driver-ABI finding, not proof that no RTC6226 silicon revision has any internal interference-rejection capability. No public RTC6226 register-level documentation or confirmed OEM implementation was found in this audit.
- Classification: **header/source confirmed for the inspected public driver; silicon capability and alternate OEM implementations unknown**.

### Notch / spur rejection: no safe userspace implementation found

A deeper audit of the public RTC6226 driver does not reveal a usable notch-filter path:

- `SET_NOTCH_FILTER` is declared in the V4L2 header, but the declaration sits in the explicitly IRIS-specific private-control range. The common `vidioc_s_ctrl` switch has no matching case and returns `-EINVAL` from its default branch.
- RTC6226 also declares vendor controls named `SPUR_FREQ`, `SPUR_SELECTION`, `UPDATE_SPUR_TABLE`, `INTF_LOW_THRESHOLD` and `INTF_HIGH_THRESHOLD`. The inspected common driver does not implement these in `vidioc_s_ctrl` either. `SPUR_FREQ_RMSSI` is explicitly accepted as a no-op.
- The RTC6226 driver exposes a digital I2S audio path, but the Xperia Qualcomm route sends tuner audio through the audio HAL directly. The app's PCM capture path is for recording/pre-roll; it does not sit inline with normal playback. Filtering captured samples would therefore change recordings only, not what the listener hears.
- A userspace implementation must not write guessed I2C register addresses or undocumented bitfields. That could corrupt tuner configuration or break reception. The public RTC6226 documentation available in this audit does not specify a programmable notch/spur register interface.

Conclusion: do not advertise the Iris `SET_NOTCH_FILTER` as an RTC6226 feature and do not send speculative spur controls. A real hardware implementation requires a confirmed RTC6226 register map/patch sequence from RichWave or an OEM kernel implementation that actually handles these controls. A software audio notch would require changing the Xperia playback architecture to an inline PCM path and is not a safe drop-in change to the current direct HAL route.
### UI capability flags must match backend behavior

- The RTC6226 backend exposes the ABI commands for antenna selection and automatic AF (`ANTENNA` and `AF_JUMP`). Their actual effect depends on the target kernel driver; some inspected public revisions accept them as no-ops.
- Android capability flags expose antenna selection and automatic AF accordingly. This describes available command interfaces, not guaranteed hardware behavior on every OEM kernel.
- Notch filtering remains disabled: the inspected public header places its control in an IRIS-specific block and the inspected RTC6226 `s_ctrl` has no matching implementation.
- Classification: **command ABI and inspected driver behavior confirmed; per-device hardware effect requires device testing**.

### Android preference-to-driver capability policy

The current RTC6226 preference matrix is intentionally based on the command ABI and verified driver behavior, not on guesses about silicon:

| Preference | RTC6226 policy | Evidence / limitation |
|---|---|---|
| Stereo | Exposed | `VIDIOC_G_TUNER` reports `rxsubchans`; `VIDIOC_S_TUNER` changes mono/stereo |
| Soft mute | Exposed | `SOFT_MUTE` updates the `MPXCFG` soft-mute bit |
| Notch filter | Unsupported | Header ID is in the IRIS-specific control range; no RTC6226 `s_ctrl` case; spur-control alternatives are also unimplemented in the inspected driver |
| Antenna | Exposed; command sent best-effort | `ANTENNA` ABI exists; Sony SM8450 source accepts it as a no-op |
| Signal threshold | Exposed | `SIGNAL_TH` calls `rtc6226_set_rssi_threshold()` |
| Background RDS interrupt reduction | Exposed with RTC6226-specific wording | `LP_MODE` gates RDS interrupts; tuner-current savings are unverified |
| Auto AF | Exposed; command sent best-effort | `AF_JUMP` ABI exists; Sony SM8450 source accepts it as a no-op |
| Region / band | Exposed | Uses standard `VIDIOC_S_TUNER` range fields; readback is verified |
| Channel spacing | Exposed | RTC6226 `SPACING` control updates the hardware spacing register |
| Volume | Exposed | Standard `V4L2_CID_AUDIO_VOLUME` updates the hardware volume field |
| Search-list scan | Not enabled | Public Sony/common driver has a kernel-side 20-entry bounds risk |

Optional antenna, Auto AF, and soft-mute commands do not prevent radio startup if an OEM driver rejects them. This preserves basic reception on driver variants with incomplete optional-control support. A successful ioctl alone cannot prove that a no-op kernel implementation changed hardware state.


## Expanded private-control audit: RTC6226 versus Qualcomm Iris

This section records a wider cross-check of the RTC6226 private-control enum against public RTC6226 and Qualcomm Iris implementations. The important distinction is that the enum is a shared/extended Qualcomm V4L2 ABI namespace; an identifier being present in `radio-rtc6226.h` does not mean the RTC6226 I2C driver implements it.

### Evidence set

In addition to the common Android `kernel/msm` source cited above, the same RTC6226 driver family was cross-checked in public OnePlus SM8250/SM8350, Sony SM8350, Xiaomi SM8250, Samsung-derived, and Sony SM8450 source trees. These are related downstream copies of the same RichWave/Qualcomm driver lineage, not independent silicon specifications. The inspected implementations retain the same key behavior: the control switch handles a limited RTC6226 subset, accepts some controls as no-ops, and sends unrecognized IDs to `-EINVAL`.

The Sony Qualcomm Iris driver was also inspected as a comparison implementation. It demonstrates what several of the similarly named controls mean in the *Iris HCI architecture*, but that implementation is not transferable to the RTC6226 I2C register interface.

References:
- [OnePlus SM8250 RTC6226 common driver](https://github.com/OnePlusOSS/android_kernel_oneplus_sm8250/blob/cad09e061ef6cf689a4a1e54d27562e0f042236a/drivers/media/radio/rtc6226/radio-rtc6226-common.c)
- [Sony SM8350 RTC6226 header](https://github.com/LineageOS/android_kernel_sony_sm8350/blob/a1037e6d2efeb084577e353aaebc620a53b712c8/drivers/media/radio/rtc6226/radio-rtc6226.h)
- [Qualcomm Iris driver: notch, thresholds and spur table](https://github.com/sonyxperiadev/kernel-copyleft/blob/d8ea3965e92b86b0452cc65ba9fd6f513a8669fb/drivers/media/radio/radio-iris.c)
- [Qualcomm FM userspace control enum](https://github.com/sonyxperiadev/vendor-qcom-opensource-fm/blob/aabbad189c592aa67facec37bb4d52eb5f991738/jni/FmConst.h)

### RTC6226 control findings

| RTC6226 header control | Offset | Result in inspected RTC6226 driver | Interpretation |
|---|---:|---|---|
| `IOVERC` | `+0x18` | No matching handler; default rejects it | Name appears only in the private enum. Exact meaning/value range not established. |
| `INTDET` | `+0x19` | No matching handler; default rejects it | Do not equate this ID with Iris `INTF_LOW_THRESHOLD` / `INTF_HIGH_THRESHOLD`; those are separate IDs. |
| `MPX_DCC` | `+0x1A` | No matching handler; default rejects it | MPX-related name alone does not establish a programmable DC-cancellation control. |
| `AF_JUMP` | `+0x1B` | Explicit no-op success branch | ABI accepts the request, but this implementation does not perform an AF jump. |
| `RSSI_DELTA` | `+0x1C` | No matching handler; default rejects it | No supported delta control established. |
| `HLSI` | `+0x1D` | No matching handler; default rejects it | Iris has a working HLSI receive-configuration command; RTC6226 does not implement that handler in the inspected source. |
| `SET_NOTCH_FILTER` | `+0x28` | In a header block explicitly labelled IRIS-specific; no RTC6226 handler | Not an RTC6226-supported V4L2 control in the inspected driver. |
| `INTF_LOW_THRESHOLD` / `INTF_HIGH_THRESHOLD` | `+0x2D` / `+0x2E` | No matching RTC6226 handler; default rejects them | Iris uses these as low/high channel-interference detection thresholds via HCI. This is channel validation, not a user-facing notch-filter toggle. |
| `SINR_THRESHOLD` / `SINR_SAMPLES` | `+0x2F` / `+0x30` | No matching RTC6226 handler; default rejects them | Iris uses them in channel-quality/validity detection; RTC6226 implementation not found. |
| `SPUR_FREQ` | `+0x31` | No matching RTC6226 handler; default rejects it | Iris uses it to stage one spur frequency in a firmware table. |
| `SPUR_FREQ_RMSSI` | `+0x32` | Explicit empty case / no-op | The ioctl can return success without storing or programming the value. |
| `SPUR_SELECTION` | `+0x33` | No matching RTC6226 handler; default rejects it | Iris uses this to stage enable/disable for the corresponding spur-table entry. |
| `UPDATE_SPUR_TABLE` | `+0x34` | No matching RTC6226 handler; default rejects it | Iris commits its staged spur table to firmware default-data storage; no RTC6226 equivalent found. |
| `VALID_CHANNEL` | `+0x35` | No matching RTC6226 handler; default rejects it | Iris calculates channel validity using SINR and interference-detector bounds; RTC6226 equivalent not found. |

The exact offsets above follow the enum sequence in the public RTC6226 header. The table describes the inspected source implementations, not a claim that the silicon itself cannot contain undocumented circuitry.

### What the Iris implementation actually does

The Iris source resolves some of the previously ambiguous names:

- `SET_NOTCH_FILTER` calls `hci_set_notch_filter()`, which sends a one-byte enable/value through the Iris FM receive-control HCI opcode `HCI_OCF_FM_EN_NOTCH_CTRL`. This is a firmware/HCI command path, not an RTC6226 I2C register write.
- `HLSI` reads the current receive configuration, updates its HLSI field, then writes the receive configuration back through Iris HCI.
- `INTF_LOW_THRESHOLD` and `INTF_HIGH_THRESHOLD` read the channel-detection thresholds, update one bound, then write the complete threshold structure through Iris HCI.
- `SINR_THRESHOLD` and `SINR_SAMPLES` use the same Iris channel-detection-threshold structure.
- Iris `SPUR_FREQ`, `SPUR_FREQ_RMSSI`, and `SPUR_SELECTION` stage frequency, RMSSI threshold, and enable state in parallel arrays. `UPDATE_SPUR_TABLE` writes entries in groups of up to five using the `CKK_SPUR` default-data mode. Each programmed entry contains a spur frequency, enable/disable value, and RMSSI threshold.

This confirms that the names are not meaningless in the Iris ecosystem. It does **not** establish that RTC6226 supports the same firmware commands, register layout, value ranges, or table format. The RTC6226 common driver does not bridge these controls to the Iris HCI transport.

### IOVER C / INTDET / MPX_DCC: remaining uncertainty

Searches across the public RTC6226 driver/header copies and the public Sony Qualcomm FM userspace/kernel sources did not reveal a reliable implementation or documented value semantics for the RTC6226 enum entries `IOVERC`, `INTDET`, or `MPX_DCC`. They remain unresolved ABI names, not implementation candidates. In particular:
- `INTDET` must not be conflated with the Iris channel-detection threshold controls.
- `MPX_DCC` must not be assumed to be a user-adjustable MPX DC-removal switch.
- `IOVERC` must not be assigned a guessed meaning from its abbreviation.

No RTC6226 register map, command payload specification, or OEM handler was found that would justify sending these IDs or synthesizing I2C writes.

### Updated conclusion

The public evidence is now strong enough to say:
1. The RTC6226 header contains a number of shared/legacy/private control names that are not implemented by the inspected RTC6226 driver.
2. Some are explicit no-ops; many fall through to `-EINVAL`.
3. Iris has real implementations for notch filtering, interference thresholds, channel validation, and spur-table programming, but they use a separate HCI/firmware protocol.
4. There is still no public evidence that those Iris commands map to RTC6226 registers or are supported by RTC6226 silicon.
5. The app must keep these controls out of the RTC6226 UI/backend until RichWave documentation or an actual RTC6226 OEM implementation establishes the protocol. Do not copy Iris command IDs/payloads into the RTC6226 I2C backend.

This is a broad public-source audit, not a mathematically exhaustive search of private OEM repositories or confidential RichWave documentation. The exact stock Xperia kernel binary/source and a RichWave register/programming manual would be the next authoritative evidence sources.


### Additional cross-check: legacy Qualcomm Tavarua MPX_DCC

A separate search found an implementation of `MPX_DCC` in the older Qualcomm Tavarua/Iris-family driver (`radio-tavarua.c`). There it is not a user-adjustable notch or DC-filter switch: the driver freezes and reads a 20-bit signed MPX_DCC measurement through Qualcomm's XFR/peek-poke interface, then uses the current and adjacent-channel measurements as part of station-validity detection. This is a different Qualcomm hardware/firmware path and does not provide an RTC6226 implementation or transferable register addresses.

Reference: [Qualcomm Tavarua MPX_DCC channel-validation code](https://android.googlesource.com/kernel/msm/+/0e82fb22e134c8cca87e28725bbdae719b70251/drivers/media/radio/radio-tavarua.c).

This gives a plausible historical meaning for the *name* MPX_DCC in Qualcomm FM code, but not proof that the RTC6226 enum entry has the same semantics. The RTC6226 driver still has no handler for its `MPX_DCC` ID. `IOVERC` and `INTDET` remain unresolved: no reliable control implementation or documented value semantics were located in the public sources searched.

### RSSI is not signed RMSSI on RTC6226

The inspected RTC6226 driver's `VIDIOC_G_TUNER` sets `tuner.signal` directly to `registers[RSSI] & RSSI_RSSI`, and its comment explicitly describes the field as raw `0..0xff`, with larger values meaning stronger signal. The same driver logs this register as dBµV in `rtc6226_get_freq()`. This is not the signed low-byte RMSSI representation used by Qualcomm Iris/HCI.

The current shared `decode_rmssi()` conversion is therefore not semantically valid for RTC6226: values 0..127 remain positive and values 128..255 become negative, while the Android RMSSI UI expects a signed -128..127 value calibrated like dBm. This can produce misleading signal bars. The correct follow-up is a separate raw RTC6226 RSSI field and a clearly relative UI scale; do not manufacture a dBm conversion without measurements.

The driver's seek threshold path divides the supplied threshold by four before writing the 4-bit threshold field. Its header defines `MIN_RSSI=0`, `MAX_RSSI=15`, and `DEFAULT_RSSI_TH=8`. The inspected range check uses `(rssi < MIN_RSSI) && (rssi > MAX_RSSI)`, which can never be true; this is a kernel-driver validation bug, not something userspace can repair. The app's current RTC presets (4, 8, 16, 24) are within the intended raw threshold scale, but the mapping must not be presented as a calibrated dBm scale.

References:
- [RTC6226 common driver: G_TUNER raw signal field and seek threshold](https://android.googlesource.com/kernel/msm/%2B/03ce931ca7831ca627405a8d231ea15cd306a72d/drivers/media/radio/rtc6226/radio-rtc6226-common.c)
- [RTC6226 header: RSSI limits and default threshold](https://android.googleid.googlesource.com/kernel/msm-modules/bt/%2B/refs/heads/android-msm-eos-5.15-tm-wear-kr3-pixel-watch/rtc6226/radio-rtc6226.h)

### Application-side RTC6226 RSSI presentation

The app now treats `V4L2_TUNER.signal` as an unsigned RTC6226 raw RSSI value instead of decoding its high bit as a sign bit. For the existing signal-bar UI only, raw 0..255 is mapped monotonically into the legacy bar input interval -110..-50. This is a relative display proxy, **not** a calibrated dBm or dBµV measurement. The seek threshold remains a separate tuner-side control and is not affected by this presentation mapping.

The RTC6226 hardware search-list FIFO decoder is also now connected to the active search result event: when the driver emits `NEW_SRCH_LIST` during an active scan, the decoded frequencies are delivered as the completed station list instead of being logged and discarded. The normal `SCAN_NEXT` flow remains the safe fallback. The app still does not start `SCAN_FOR_STRONG` automatically because inspected driver revisions write into a fixed station array without checking its capacity; the `SRCH_CNT` control is accepted as a no-op in the inspected source, so it cannot be relied on to cap that array.


## Device-side diagnostic audit

The current diagnostic build performs a read-only control audit when the RTC6226 backend initializes. It first tries `VIDIOC_QUERYCTRL` with `V4L2_CTRL_FLAG_NEXT_CTRL` to obtain actual driver-advertised control names, types, ranges, defaults and flags. If that enumeration is unsupported, it queries descriptors for the known control IDs individually. It then issues `VIDIOC_G_CTRL` for the published RTC6226 control IDs and standard audio volume/mute/power controls, logging returned values or errno. It never writes these experimental controls. A `G_CTRL` or `QUERYCTRL` success proves only that the driver answered that query; it does not prove a matching setter exists or that the hardware feature works.

The Android app's Info settings screen can export a bounded ZIP containing filtered Logcat, recent `dmesg`, FM-related sysfs/device metadata, app/device build metadata, and tuner preferences. The capture is read-only, does not clear Logcat, and does not stop FM playback. Logcat filter includes `RFM-QCOM` (native backend trace), `RFM-DIAG`, Shell, AndroidRuntime errors and ActivityManager warnings. The archive intentionally excludes audio and recording content.
