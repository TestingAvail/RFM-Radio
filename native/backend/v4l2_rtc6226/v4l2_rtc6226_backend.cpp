#include "v4l2_rtc6226_backend.h"
#include "../../ctl_server.h"
#include "../../rmssi.h"
#include "../../oirt_channel_plan.h"
#include "../qcom_fm_controls.h"

#include <cstdio>
#include <cstring>
#include <errno.h>
#include <linux/videodev2.h>
#include <unistd.h>
#include <algorithm>
#include <vector>

namespace {

constexpr Logger kRtc6226Log{"rtc6226"};
// RW_PRIBASE (V4L2_CID_USER_BASE | 0xf000) + (DEVICEID << 4) + 9.
constexpr uint32_t kRtc6226DeviceId = 0;
constexpr uint32_t kRtc6226CtrlBand =
        (V4L2_CID_USER_BASE | 0xF000) + (kRtc6226DeviceId << 4) + 9;
static_assert(kRtc6226CtrlBand == 0x0098F909u);
constexpr int kRtc6226Band87To108Mhz = 0;
constexpr int kRtc6226Band76To108Mhz = 1;
constexpr int kRtc6226Band76To91Mhz = 2;
constexpr int kRtc6226Band64To76Mhz = 3;
constexpr int kRtc6226TunerProbeMaxAttempts = 10;
constexpr uint32_t kRtc6226MaxReadBytes = 256;
constexpr unsigned int kOirtTuneSettleUs = 50000;
constexpr unsigned int kOirtTunePollUs = 10000;
constexpr int kOirtTunePollAttempts = 20;
constexpr size_t kOirtMaxSearchResults = 25;

// RTC6226 read() uses the syscall count as a FIFO selector, not a byte limit.
bool is_rtc6226_read_fifo_supported(int index) {
    switch (index) {
        case kTavaruaBufEvents:
        case kTavaruaBufRtRds:
        case kTavaruaBufPsRds:
        case kTavaruaBufRawRds:
        case kTavaruaBufAfList:
        case kTavaruaBufRtPlus:
        case kTavaruaBufErt:
            return true;
        default:
            return false;
    }
}

}  // namespace

V4l2Rtc6226Backend::V4l2Rtc6226Backend() : V4l2QcomBackend(kRtc6226Log) {
}

V4l2Rtc6226Backend::~V4l2Rtc6226Backend() {
    stop_oirt_search();
}

bool V4l2Rtc6226Backend::enable(const StartupConfig &config) {
    stop_oirt_search();
    reported_stereo_.store(-1);
    requested_stereo_enabled_ = config.stereo;
    requested_auto_af_enabled_ = config.auto_af;
    if (config.region == StartupRegion::kOirt) {
        // Hardware CHSPACE accepts only 50/100/200 kHz. The OIRT raster is
        // implemented with direct 10 kHz-resolution S_FREQUENCY commands.
        StartupConfig hardware_config = config;
        hardware_config.spacing_khz = 50;
        hardware_config.stereo = false;  // Polar-modulation stereo is not exposed by this driver.
        hardware_config.auto_af = false; // Historical OIRT does not use RDS/AF.
        return V4l2QcomBackend::enable(hardware_config);
    }
    non_oirt_spacing_khz_ = config.spacing_khz;
    return V4l2QcomBackend::enable(config);
}

bool V4l2Rtc6226Backend::disable() {
    stop_oirt_search();
    return V4l2QcomBackend::disable();
}

void V4l2Rtc6226Backend::shutdown() {
    stop_oirt_search();
    V4l2QcomBackend::shutdown();
}

bool V4l2Rtc6226Backend::set_frequency(uint32_t frequency_khz) {
    if (oirt_search_running_) {
        return set_status(false, "ERR_BUSY");
    }
    if (fm_storage_.band_type == FM_RX_OIRT) {
        frequency_khz = snap_oirt_frequency_khz(frequency_khz);
    }
    return V4l2QcomBackend::set_frequency(frequency_khz);
}

bool V4l2Rtc6226Backend::jump(int direction, uint32_t *new_frequency) {
    if (oirt_search_running_) {
        return set_status(false, "ERR_BUSY");
    }
    if (fm_storage_.band_type != FM_RX_OIRT) {
        return V4l2QcomBackend::jump(direction, new_frequency);
    }

    uint32_t current_frequency = 0;
    if (!read_tuned_frequency(&current_frequency)) {
        return set_status(false, "ERR_FAILED");
    }
    const int next_index = nearest_oirt_channel_index(current_frequency) + (direction >= 0 ? 1 : -1);
    const uint32_t target = oirt_channel_frequency_khz(next_index);
    if (target == 0) {
        return set_status(false, "ERR_FAILED");
    }
    const bool accepted = V4l2QcomBackend::set_frequency(target);
    if (accepted && new_frequency != nullptr) {
        *new_frequency = target;
    }
    return set_status(accepted, accepted ? nullptr : "ERR_FAILED");
}

bool V4l2Rtc6226Backend::seek(int direction) {
    if (fm_storage_.band_type != FM_RX_OIRT) {
        return V4l2QcomBackend::seek(direction);
    }
    return set_status(start_oirt_search(false, direction), "ERR_FAILED");
}

bool V4l2Rtc6226Backend::search() {
    if (fm_storage_.band_type != FM_RX_OIRT) {
        return V4l2QcomBackend::search();
    }
    return set_status(start_oirt_search(true, 1), "ERR_FAILED");
}

bool V4l2Rtc6226Backend::cancel_search() {
    if (fm_storage_.band_type != FM_RX_OIRT && !oirt_search_running_) {
        return V4l2QcomBackend::cancel_search();
    }

    // The worker emits the terminal event after observing cancellation.
    stop_oirt_search();
    return set_status(true, nullptr);
}

bool V4l2Rtc6226Backend::set_power_mode(bool low_power) {
    if (oirt_search_running_) {
        return set_status(false, "ERR_BUSY");
    }
    return V4l2QcomBackend::set_power_mode(low_power);
}

bool V4l2Rtc6226Backend::set_stereo(bool enabled) {
    if (oirt_search_running_) {
        return set_status(false, "ERR_BUSY");
    }
    if (fm_storage_.band_type == FM_RX_OIRT) {
        log("audio", "OIRT polar stereo decoding is unavailable through the RTC6226 V4L2 API; forcing mono");
        return V4l2QcomBackend::set_stereo(false);
    }
    requested_stereo_enabled_ = enabled;
    return V4l2QcomBackend::set_stereo(enabled);
}

bool V4l2Rtc6226Backend::set_auto_af(bool enabled) {
    if (fm_storage_.band_type == FM_RX_OIRT) {
        // RDS is disabled, so AF jumps cannot be meaningful in this band.
        return set_status(true, nullptr);
    }
    requested_auto_af_enabled_ = enabled;
    return V4l2QcomBackend::set_auto_af(enabled);
}

bool V4l2Rtc6226Backend::set_spacing(int spacing_khz) {
    if (oirt_search_running_) {
        return set_status(false, "ERR_BUSY");
    }
    if (fm_storage_.band_type == FM_RX_OIRT) {
        if (spacing_khz != static_cast<int>(kOirtChannelSpacingKhz)) {
            return set_status(false, "ERR_CNS_REG");
        }
        // Physical CHSPACE is only a hardware-seek parameter; keep it valid
        // while manual tuning and software seek/scan use the 30 kHz grid.
        return V4l2QcomBackend::set_spacing(50);
    }
    if (spacing_khz == static_cast<int>(kOirtChannelSpacingKhz)) {
        return set_status(false, "ERR_CNS_REG");
    }
    non_oirt_spacing_khz_ = spacing_khz;
    return V4l2QcomBackend::set_spacing(spacing_khz);
}

bool V4l2Rtc6226Backend::set_region(StartupRegion region) {
    stop_oirt_search();
    const bool was_oirt = fm_storage_.band_type == FM_RX_OIRT;
    const bool entering_oirt = region == StartupRegion::kOirt && !was_oirt;

    // Disable RDS before changing the tuner band. The RTC6226 driver can
    // otherwise keep delivering RDS groups while its OIRT limits are applied.
    if (entering_oirt && !set_v4l2_ctrl(kV4l2CtrlRdsOn, 0)) {
        return set_status(false, "ERR_FAILED");
    }

    if (!V4l2QcomBackend::set_region(region)) {
        if (entering_oirt) {
            setup_rds_for_region(FM_RX_RDS_SYSTEM);
        }
        return false;
    }

    if (region == StartupRegion::kOirt) {
        if (!V4l2QcomBackend::set_spacing(50) ||
            !V4l2QcomBackend::set_stereo(false)) {
            return set_status(false, "ERR_FAILED");
        }
        return set_status(true, nullptr);
    }

    if (was_oirt) {
        // Re-enable RDS and restore the ordinary RT/PS/AF group filters.
        if (!setup_rds_for_region(FM_RX_RDS_SYSTEM) ||
            !V4l2QcomBackend::set_spacing(non_oirt_spacing_khz_) ||
            !V4l2QcomBackend::set_stereo(requested_stereo_enabled_) ||
            !V4l2QcomBackend::set_auto_af(requested_auto_af_enabled_)) {
            return set_status(false, "ERR_FAILED");
        }
    }
    return set_status(true, nullptr);
}

bool V4l2Rtc6226Backend::read_tuned_frequency(uint32_t *frequency_khz) {
    if (fd_radio_ < 0 || frequency_khz == nullptr) {
        return false;
    }
    struct v4l2_frequency frequency = {
            .tuner = 0,
            .type = V4L2_TUNER_RADIO,
    };
    if (v4l2_ioctl(fd_radio_.load(), VIDIOC_G_FREQUENCY, &frequency) < 0) {
        return false;
    }
    *frequency_khz = freq_to_khz(frequency.frequency);
    return true;
}

bool V4l2Rtc6226Backend::read_tuner_signal(uint32_t *signal) {
    if (fd_radio_ < 0 || signal == nullptr) {
        return false;
    }
    struct v4l2_tuner tuner = {
            .index = 0,
            .type = V4L2_TUNER_RADIO,
    };
    if (v4l2_ioctl(fd_radio_.load(), VIDIOC_G_TUNER, &tuner) < 0) {
        return false;
    }
    // The RTC6226 driver's G_TUNER signal is the raw RSSI register (0..255).
    *signal = tuner.signal;
    return true;
}

bool V4l2Rtc6226Backend::tune_oirt_channel(uint32_t frequency_khz, bool cancellable) {
    if (oirt_channel_index(frequency_khz) < 0 || fd_radio_ < 0) {
        return false;
    }
    struct v4l2_frequency frequency = {
            .tuner = 0,
            .type = V4L2_TUNER_RADIO,
            .frequency = khz_to_freq(frequency_khz),
    };
    if (v4l2_ioctl(fd_radio_.load(), VIDIOC_S_FREQUENCY, &frequency) < 0) {
        const int saved_errno = errno;
        log("search", "OIRT tune %u kHz failed errno=%d (%s)", frequency_khz, saved_errno, strerror(saved_errno));
        return false;
    }

    for (int attempt = 0; attempt < kOirtTunePollAttempts; ++attempt) {
        if (cancellable && oirt_search_cancelled_) {
            return false;
        }
        uint32_t actual = 0;
        if (read_tuned_frequency(&actual) && actual == frequency_khz) {
            sleep_us(kOirtTuneSettleUs);
            return !cancellable || !oirt_search_cancelled_;
        }
        sleep_us(kOirtTunePollUs);
    }
    return false;
}

bool V4l2Rtc6226Backend::should_suppress_tune_event() {
    if (oirt_search_running_.load()) {
        return true;
    }

    if (!oirt_search_completion_event_pending_.load()) {
        return false;
    }

    uint32_t actual_frequency = 0;
    if (!read_tuned_frequency(&actual_frequency)) {
        // Do not permanently swallow later user-initiated tunes if the driver
        // temporarily cannot report the current frequency.
        oirt_search_completion_event_pending_.store(false);
        log("event", "could not verify final OIRT search tune; allowing the event through");
        return false;
    }

    const uint32_t expected_frequency =
            oirt_search_completion_event_frequency_khz_.load();
    oirt_search_completion_event_pending_.store(false);

    if (actual_frequency != expected_frequency) {
        // A new user tune superseded the search result before its queued event
        // was consumed, so this event must be handled normally.
        log("event", "OIRT search completion event superseded: expected=%u actual=%u",
                expected_frequency, actual_frequency);
        return false;
    }

    // Consume one queued completion event. Any further queued tune events see
    // the same final hardware frequency and are therefore harmless.
    log("event", "consumed queued OIRT search completion tune=%u", actual_frequency);
    return true;
}

void V4l2Rtc6226Backend::publish_oirt_search_completion_frequency(
        uint32_t frequency_khz,
        bool reset_station_metadata
) {
    if (frequency_khz == 0) {
        return;
    }

    oirt_search_completion_event_frequency_khz_.store(frequency_khz);
    oirt_search_completion_event_pending_.store(true);

    radio_state_patch_t patch = reset_station_metadata
            ? make_station_metadata_reset_patch()
            : radio_state_patch_empty();
    patch.frequency_khz = static_cast<int>(frequency_khz);
    send_radio_state_patch(&patch);
}

bool V4l2Rtc6226Backend::start_oirt_search(bool scan, int direction) {
    if (fd_radio_ < 0 || !power_on_completed_) {
        return false;
    }
    std::lock_guard<std::mutex> lock(oirt_worker_mutex_);
    if (oirt_search_running_) {
        return false;
    }
    if (oirt_worker_.joinable()) {
        oirt_worker_.join();
    }
    oirt_search_cancelled_ = false;
    oirt_search_is_scan_ = scan;
    oirt_search_running_ = true;
    try {
        oirt_worker_ = std::thread([this, scan, direction]() {
            run_oirt_search(scan, direction);
        });
    } catch (...) {
        oirt_search_running_ = false;
        return false;
    }
    return true;
}

void V4l2Rtc6226Backend::stop_oirt_search() {
    std::thread worker;
    {
        std::lock_guard<std::mutex> lock(oirt_worker_mutex_);
        oirt_search_cancelled_ = true;
        if (oirt_worker_.joinable()) {
            worker = std::move(oirt_worker_);
        }
    }
    if (worker.joinable()) {
        worker.join();
    }
    oirt_search_running_ = false;
}

void V4l2Rtc6226Backend::run_oirt_search(bool scan, int direction) {
    uint32_t original_frequency = 0;
    const bool have_original_frequency = read_tuned_frequency(&original_frequency);
    int threshold = -1;
    if (!get_v4l2_ctrl(kV4l2CtrlSignalThreshold, &threshold) || threshold < 0 || threshold > 255) {
        log("search", "cannot read RTC6226 RSSI threshold; aborting OIRT software search");
        if (scan) {
            send_search_done(nullptr, 0);
        } else {
            send_native_event("seek_done");
        }
        oirt_search_running_ = false;
        return;
    }

    if (scan) {
        std::vector<int> stations;
        bool in_station = false;
        uint32_t peak_frequency = 0;
        uint32_t peak_signal = 0;

        for (int index = 0; index < kOirtChannelCount; ++index) {
            if (oirt_search_cancelled_) {
                break;
            }

            const uint32_t frequency = oirt_channel_frequency_khz(index);
            if (!tune_oirt_channel(frequency)) {
                if (!oirt_search_cancelled_) {
                    log("search", "OIRT scan tune failed at %u kHz", frequency);
                }
                break;
            }

            uint32_t signal = 0;
            if (!read_tuner_signal(&signal)) {
                log("search", "OIRT scan RSSI read failed at %u kHz", frequency);
                break;
            }

            if (signal >= static_cast<uint32_t>(threshold)) {
                if (!in_station) {
                    in_station = true;
                    peak_frequency = frequency;
                    peak_signal = signal;
                } else if (signal > peak_signal) {
                    peak_frequency = frequency;
                    peak_signal = signal;
                }
            } else if (in_station) {
                if (stations.size() < kOirtMaxSearchResults) {
                    stations.push_back(static_cast<int>(peak_frequency));
                    send_search_progress(static_cast<int>(stations.size()));
                }
                in_station = false;
            }

            if ((index % 10) == 0) {
                send_search_progress(static_cast<int>(stations.size()));
            }
        }

        if (in_station && stations.size() < kOirtMaxSearchResults) {
            stations.push_back(static_cast<int>(peak_frequency));
        }

        if (have_original_frequency &&
                !tune_oirt_channel(snap_oirt_frequency_khz(original_frequency), false)) {
            log("search", "failed to restore OIRT frequency %u kHz after scan",
                    original_frequency);
        }

        uint32_t final_frequency = 0;
        if (!read_tuned_frequency(&final_frequency) && have_original_frequency) {
            final_frequency = snap_oirt_frequency_khz(original_frequency);
        }
        // A scan is non-destructive: restore and explicitly publish the station
        // that was selected before the scan, including after cancellation.
        publish_oirt_search_completion_frequency(final_frequency, false);
        send_search_done(
                stations.empty() ? nullptr : stations.data(),
                static_cast<int>(stations.size())
        );
        log("search", "OIRT software scan complete stations=%zu cancelled=%d final_frequency=%u",
                stations.size(), oirt_search_cancelled_ ? 1 : 0, final_frequency);
    } else {
        const int start_index = have_original_frequency
                ? nearest_oirt_channel_index(original_frequency)
                : 0;
        const int step_direction = direction >= 0 ? 1 : -1;
        uint32_t found_frequency = 0;

        for (int step = 1; step <= kOirtChannelCount; ++step) {
            if (oirt_search_cancelled_) {
                break;
            }

            int index = (start_index + step_direction * step) % kOirtChannelCount;
            if (index < 0) {
                index += kOirtChannelCount;
            }

            const uint32_t frequency = oirt_channel_frequency_khz(index);
            if (!tune_oirt_channel(frequency)) {
                if (!oirt_search_cancelled_) {
                    log("search", "OIRT seek tune failed at %u kHz", frequency);
                }
                break;
            }

            uint32_t signal = 0;
            if (!read_tuner_signal(&signal)) {
                log("search", "OIRT seek RSSI read failed at %u kHz", frequency);
                break;
            }

            if (signal >= static_cast<uint32_t>(threshold)) {
                found_frequency = frequency;
                break;
            }
        }

        const bool found = found_frequency != 0 && !oirt_search_cancelled_;
        if (!found && have_original_frequency) {
            if (!tune_oirt_channel(snap_oirt_frequency_khz(original_frequency), false)) {
                log("search", "failed to restore OIRT frequency %u kHz after seek",
                        original_frequency);
            }
        }

        uint32_t final_frequency = 0;
        if (!read_tuned_frequency(&final_frequency)) {
            final_frequency = found
                    ? found_frequency
                    : (have_original_frequency ? snap_oirt_frequency_khz(original_frequency) : 0);
        }
        const bool found_and_selected = found && final_frequency == found_frequency;
        publish_oirt_search_completion_frequency(final_frequency, found_and_selected);

        send_native_event("seek_done");
        log("search", "OIRT software seek %s frequency=%u final_frequency=%u cancelled=%d",
                found_and_selected ? "found" : "not_found",
                found_frequency,
                final_frequency,
                oirt_search_cancelled_ ? 1 : 0);
    }

    oirt_search_running_ = false;
}

// RTC6226 exposes signal strength and actual stereo reception through
// VIDIOC_G_TUNER; the Qualcomm/Iris SINR control is not its status API.
bool V4l2Rtc6226Backend::request_signal_metric() {
    if (!can_request_signal_metric()) {
        return false;
    }

    return command_publish_rmssi();
}

// Reads one RTC6226 FIFO using the driver's count-as-selector read() ABI.
ssize_t V4l2Rtc6226Backend::read_device(int fd, void *buffer, size_t /*buffer_size*/, int fifo_index) {
    return ::read(fd, buffer, static_cast<size_t>(fifo_index));
}

// RTC6226 is a standalone I2C V4L2 tuner; Qualcomm's fm_dl bootstrap
// belongs to the legacy Tavarua/Iris path and must not run for it.
bool V4l2Rtc6226Backend::should_use_direct_transport_on_open() {
    read_fallback_ = false;
    log("open", "mode=direct_v4l2 reason=rtc6226_driver_detected");
    return true;
}

// Completes startup for RTC6226, which does not wait on Qualcomm RADIO_READY events.
bool V4l2Rtc6226Backend::wait_for_power_on_ready() {
    struct v4l2_tuner tuner = {
            .index = 0,
            .type = V4L2_TUNER_RADIO,
    };

    bool tuner_ioctl_ok = false;
    int last_ioctl_errno = 0;
    int probe_attempts = 0;

    // G_TUNER is only a best-effort probe: some RTC6226 drivers do not
    // implement it, and a zero signal level is valid when no station is tuned.
    // A successful query may enqueue a driver event, so never poll after success.
    for (int attempt = 0; attempt < kRtc6226TunerProbeMaxAttempts; ++attempt) {
        probe_attempts = attempt + 1;

        if (v4l2_ioctl(fd_radio_.load(), VIDIOC_G_TUNER, &tuner) == 0) {
            tuner_ioctl_ok = true;
            break;
        }

        last_ioctl_errno = errno;
        if (last_ioctl_errno == ENOTTY || last_ioctl_errno == EOPNOTSUPP) {
            break;
        }

        if (attempt + 1 < kRtc6226TunerProbeMaxAttempts) {
            sleep_us(10000);
        }
    }

    log(
            "setup",
            "RTC6226 tuner probe ioctl_ok=%d attempts=%d signal=%u last_errno=%d; continuing",
            tuner_ioctl_ok ? 1 : 0,
            probe_attempts,
            tuner.signal,
            last_ioctl_errno
    );

    fm_storage_.state = RX;
    power_on_completed_ = true;
    return true;
}

// Updates the RTC6226 band limits while preserving the configured audmode.
bool V4l2Rtc6226Backend::receiver_set_band(radio_band_t band) {
    int rtc6226_band = -1;
    switch (band) {
        case FM_RX_US_EUROPE:
            rtc6226_band = kRtc6226Band87To108Mhz;
            break;
        case FM_RX_JAPAN_STANDARD:
            rtc6226_band = kRtc6226Band76To91Mhz;
            break;
        case FM_RX_JAPAN_WIDE:
            rtc6226_band = kRtc6226Band76To108Mhz;
            break;
        case FM_RX_OIRT:
            rtc6226_band = kRtc6226Band64To76Mhz;
            break;
        default:
            log("v4l2", "unsupported RTC6226 band=%d", static_cast<int>(band));
            return false;
    }

    if (!set_v4l2_ctrl(kRtc6226CtrlBand, rtc6226_band)) {
        log("v4l2", "RTC6226 set band control failed value=%d", rtc6226_band);
        return false;
    }

    band_limit_freq limits = {};
    fill_band_limits(band, &limits);

    log(
            "setup",
            "RTC6226 band control=0x%x value=%d lower_khz=%u upper_khz=%u",
            kRtc6226CtrlBand,
            rtc6226_band,
            limits.lower_limit,
            limits.upper_limit
    );

    struct v4l2_tuner tuner = {
            .index = 0,
            .type = V4L2_TUNER_RADIO,
            .rangelow = khz_to_freq(limits.lower_limit),
            .rangehigh = khz_to_freq(limits.upper_limit),
            .audmode = fm_storage_.stereo_type == FM_RX_STEREO
                    ? static_cast<uint32_t>(V4L2_TUNER_MODE_STEREO)
                    : static_cast<uint32_t>(V4L2_TUNER_MODE_MONO),
    };

    if (v4l2_ioctl(fd_radio_, VIDIOC_S_TUNER, &tuner) < 0) {
        const int saved_errno = errno;
        log("v4l2", "RTC6226 set tuner range failed, errno=%d (%s)", saved_errno, strerror(saved_errno));
        return false;
    }

    fm_storage_.band_type = band;
    return true;
}

// Reads RMSSI and publishes actual stereo reception from rxsubchans on change.
bool V4l2Rtc6226Backend::receiver_get_rmssi(int *rmssi) {
    if (fd_radio_ < 0 || rmssi == nullptr) {
        return false;
    }

    struct v4l2_tuner tuner = {
            .index = 0,
            .type = V4L2_TUNER_RADIO,
    };

    if (v4l2_ioctl(fd_radio_, VIDIOC_G_TUNER, &tuner) < 0) {
        const int saved_errno = errno;
        log("metric", "get rmssi failed, errno=%d (%s)", saved_errno, strerror(saved_errno));
        return false;
    }

    *rmssi = decode_rmssi(tuner.signal);

    // RTC6226 reports actual stereo reception in rxsubchans. Its
    // STEREO/MONO event only mirrors the configured MPX audio mode.
    const bool stereo_available = fm_storage_.band_type != FM_RX_OIRT &&
            (tuner.rxsubchans & V4L2_TUNER_SUB_STEREO) != 0;
    const int stereo_value = stereo_available ? 1 : 0;
    const int previous_stereo = reported_stereo_.exchange(stereo_value);

    if (previous_stereo != stereo_value) {
        radio_state_patch_t patch = radio_state_patch_empty();
        patch.stereo = stereo_value;
        send_radio_state_patch(&patch);
        log(
                "audio",
                "RTC6226 receive stereo=%d rxsubchans=0x%x",
                stereo_value,
                tuner.rxsubchans
        );
    }

    return true;
}

// Preserves the RTC6226 frequency range when changing only audmode.
bool V4l2Rtc6226Backend::receiver_set_stereo_mode(stereo_t mode) {
    if (fd_radio_ < 0) {
        return false;
    }

    struct v4l2_tuner tuner = {
            .index = 0,
            .type = V4L2_TUNER_RADIO,
    };

    if (
            v4l2_ioctl(fd_radio_, VIDIOC_G_TUNER, &tuner) < 0 ||
            tuner.rangelow == 0 ||
            tuner.rangehigh == 0
    ) {
        band_limit_freq limits = {};
        fill_band_limits(fm_storage_.band_type, &limits);
        tuner.rangelow = khz_to_freq(limits.lower_limit);
        tuner.rangehigh = khz_to_freq(limits.upper_limit);
    }

    tuner.audmode = mode == FM_RX_STEREO
            ? V4L2_TUNER_MODE_STEREO
            : V4L2_TUNER_MODE_MONO;

    if (v4l2_ioctl(fd_radio_, VIDIOC_S_TUNER, &tuner) < 0) {
        const int saved_errno = errno;
        log("audio", "set stereo failed, errno=%d (%s)", saved_errno, strerror(saved_errno));
        return false;
    }

    fm_storage_.stereo_type = mode;
    return true;
}

// Switches from VIDIOC_DQBUF to RTC6226's FIFO-indexed read() ABI on ENOTTY.
int32_t V4l2Rtc6226Backend::read_buffer(uint8_t *buf, uint32_t buffer_size, int index) {
    const int fd = fd_radio_.load();
    if (fd < 0 || buf == nullptr || buffer_size == 0) {
        return -1;
    }

    if (index == kTavaruaBufEvents && !thread_running_) {
        errno = EINTR;
        return -1;
    }

    if (!is_rtc6226_read_fifo_supported(index)) {
        // In particular, SearchList is FIFO 0. read(fd, ..., 0) is rejected by VFS
        // before the driver can inspect its FIFO selector, so do not fake support.
        errno = EOPNOTSUPP;
        log("v4l2", "RTC6226 FIFO index=%d is unsupported by read() transport", index);
        return -1;
    }

    if (!read_fallback_) {
        const int32_t dqbuf_bytes = V4l2QcomBackend::read_buffer(buf, buffer_size, index);
        if (dqbuf_bytes >= 0) {
            return dqbuf_bytes;
        }

        const int saved_errno = errno;
        if (saved_errno != ENOTTY) {
            errno = saved_errno;
            return -1;
        }

        read_fallback_ = true;
        log("v4l2", "VIDIOC_DQBUF returned ENOTTY; using RTC6226 FIFO read() transport");
    }

    // The driver can copy up to STD_BUF_SIZE (256 bytes) regardless of the FIFO
    // selector passed as count. Never pass a smaller caller-owned stack buffer.
    uint8_t staging[kRtc6226MaxReadBytes] = {};

    // RTC6226 poll() watches the raw RDS ring, not the event FIFO.
    // read(EVENTS) waits on the driver's separate event_queue, so read it
    // directly instead of polling an unrelated queue first.
    const ssize_t bytes = read_device(fd, staging, sizeof(staging), index);
    if (bytes < 0) {
        const int saved_errno = errno;
        if (saved_errno == EAGAIN || saved_errno == EWOULDBLOCK || saved_errno == EINTR) {
            return 0;
        }

        errno = saved_errno;
        log(
                "v4l2",
                "RTC6226 FIFO read index=%d failed, errno=%d (%s)",
                index,
                saved_errno,
                strerror(saved_errno)
        );
        return -1;
    }

    if (bytes == 0) {
        return 0;
    }

    if (
            static_cast<size_t>(bytes) > sizeof(staging) ||
            static_cast<uint32_t>(bytes) > buffer_size
    ) {
        errno = EMSGSIZE;
        log(
                "v4l2",
                "RTC6226 FIFO index=%d returned %zd bytes for caller buffer=%u",
                index,
                bytes,
                buffer_size
        );
        return -1;
    }

    std::memcpy(buf, staging, static_cast<size_t>(bytes));
    log("v4l2", "RTC6226 FIFO read index=%d bytes=%zd", index, bytes);
    return static_cast<int32_t>(bytes);
}

// RTC6226 emits STEREO/MONO events from the selected MPX mode, not actual reception.
void V4l2Rtc6226Backend::on_stereo_mode_event(bool is_stereo) {
    log(
            "event",
            "RTC6226 %s mode event ignored; receive status comes from G_TUNER",
            is_stereo ? "stereo" : "mono"
    );
}

Backend *create_v4l2_rtc6226_backend() {
    return new V4l2Rtc6226Backend();
}
