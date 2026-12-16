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

`G_TUNER` returns the driver's RSSI register as a raw 0..255 value and reports stereo through `rxsubchans`. The driver comment describes RSSI as a raw register range, not a calibrated negative dBm value. The app's current signed conversion is retained for compatibility, but its physical calibration remains unknown.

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
