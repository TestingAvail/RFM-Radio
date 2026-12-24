# RTC6226 upstream integration candidate

This branch is based directly on the upstream `master` snapshot used for the integration:
`83f59e7365e1e6b948f48bbf1fbcbd1f5dd4b17f`.

## Included changes

1. **RTC6226 hardware volume**
   - Implements the existing `Backend::set_volume` hook for RTC6226 using
     `V4L2_CID_AUDIO_VOLUME`.
   - Keeps the existing no-op success behavior for non-RTC6226 Qualcomm V4L2 devices.
   - Rejects values outside the protocol's documented 0..=15 range and refuses changes
     while the backend is busy.
   - A successful ioctl is only evidence that the driver accepted the control; actual
     audible gain behavior still requires device testing.

2. **RTC6226 tuner configuration readback**
   - After `VIDIOC_S_TUNER`, reads `VIDIOC_G_TUNER` and compares the reported
     range and audio mode with the requested values.
   - A readback error or mismatch makes region application fail.
   - This is a driver-reported state consistency check, not proof that the RF chip's
     physical registers were written or that reception works.

## Deliberately excluded

- OIRT band/raster/UI experiments.
- RSSI/RMSSI reinterpretation and calibration claims.
- Features already present in current upstream: strict command parsing, stale-AF
  filtering, AF/search-list payload bounds, transient event-read retry, and the
  RTC6226-specific ODA control guard.

## Validation status

No local build or device test is claimed by this branch preparation. Before proposing
merge, run from repository root:

```sh
make test-native
make test-java
make build-debug
```

Then test on an RTC6226 device:
- volume values 0, 1, 8, and 15, including audible gain changes;
- unsupported/out-of-range values and behavior while scanning/seeking;
- region changes for each supported non-experimental region;
- forced readback mismatch/error using the fake V4L2 device tests.

The fake-device test suite should explicitly assert the volume control ID/value and
the `S_TUNER -> G_TUNER` call sequence, including readback mismatch and ioctl error
cases, before this is treated as merge-ready.
