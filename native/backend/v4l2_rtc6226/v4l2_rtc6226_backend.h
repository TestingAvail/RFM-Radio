#pragma once

#include "../v4l2_qcom/v4l2_qcom_backend.h"

#include <atomic>
#include <cstddef>
#include <sys/types.h>
#include <mutex>
#include <thread>

// Richwave RTC6226 V4L2 backend extending V4l2QcomBackend for its standalone
// I2C startup, FIFO-indexed read() ABI, tuner range preservation, and
// rxsubchans-based stereo reception reporting.
class V4l2Rtc6226Backend : public V4l2QcomBackend {
public:
    V4l2Rtc6226Backend();
    ~V4l2Rtc6226Backend() override;

    BackendKind kind() const override {
        return BackendKind::kV4l2Rtc6226;
    }

    bool supports_region(StartupRegion region) const override {
        return region == StartupRegion::kEurope ||
               region == StartupRegion::kJapanWide ||
               region == StartupRegion::kOirt;
    }

    bool enable(const StartupConfig &config) override;
    bool disable() override;
    bool set_frequency(uint32_t frequency_khz) override;
    bool jump(int direction, uint32_t *new_frequency) override;
    bool seek(int direction) override;
    bool set_power_mode(bool low_power) override;
    bool set_stereo(bool enabled) override;
    bool set_region(StartupRegion region) override;
    bool set_spacing(int spacing_khz) override;
    bool search() override;
    bool cancel_search() override;
    bool set_auto_af(bool enabled) override;
    void shutdown() override;
    bool request_signal_metric() override;

protected:
    bool is_backend_specific_search_busy() const override {
        return oirt_search_running_.load();
    }
    bool should_suppress_tune_event() override;

    // Reads one RTC6226 FIFO using the driver's count-as-selector read() ABI;
    // virtual so host tests can model the RTC6226 read() transport.
    virtual ssize_t read_device(int fd, void *buffer, size_t buffer_size, int fifo_index);

    bool should_use_direct_transport_on_open() override;
    bool wait_for_power_on_ready() override;
    bool receiver_set_band(radio_band_t band) override;
    bool receiver_get_rmssi(int *rmssi) override;
    bool receiver_set_stereo_mode(stereo_t mode) override;
    int32_t read_buffer(uint8_t *buf, uint32_t buffer_size, int index) override;
    bool should_ignore_premature_disabled_event() const override { return !power_on_completed_; }
    void on_stereo_mode_event(bool is_stereo) override;

private:
    bool start_oirt_search(bool scan, int direction);
    void stop_oirt_search();
    void run_oirt_search(bool scan, int direction);
    void publish_oirt_search_completion_frequency(uint32_t frequency_khz, bool reset_station_metadata);
    bool read_tuned_frequency(uint32_t *frequency_khz);
    bool read_tuner_signal(uint32_t *signal);
    bool tune_oirt_channel(uint32_t frequency_khz, bool cancellable = true);

    std::mutex oirt_worker_mutex_;
    std::thread oirt_worker_;
    std::atomic<bool> oirt_search_running_{false};
    std::atomic<bool> oirt_search_cancelled_{false};
    std::atomic<bool> oirt_search_completion_event_pending_{false};
    std::atomic<uint32_t> oirt_search_completion_event_frequency_khz_{0};
    std::atomic<bool> oirt_search_is_scan_{false};
    int non_oirt_spacing_khz_ = 100;
    bool requested_stereo_enabled_ = true;
    bool requested_auto_af_enabled_ = false;

    // Actual RTC6226 reception state; separate from the configured MPX mode.
    std::atomic<int> reported_stereo_{-1};
    bool read_fallback_ = false;
};

Backend *create_v4l2_rtc6226_backend();
