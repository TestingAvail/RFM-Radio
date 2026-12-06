#include <gtest/gtest.h>

#include <linux/videodev2.h>

#include "backend/v4l2_rtc6226/v4l2_rtc6226_backend.h"

namespace {

class Rtc6226BackendHarness final : public V4l2Rtc6226Backend {
public:
    bool configure_oirt_band() {
        return open_device("/dev/radio0") && receiver_set_band(FM_RX_OIRT);
    }

    uint32_t band_control_id() const {
        return band_control_id_;
    }

    int band_control_value() const {
        return band_control_value_;
    }

    uint32_t tuner_range_low() const {
        return tuner_.rangelow;
    }

    uint32_t tuner_range_high() const {
        return tuner_.rangehigh;
    }

protected:
    int open_device_fd(const char * /*path*/) override {
        return 7;
    }

    void close_device_fd(int /*fd*/) override {
    }

    int v4l2_ioctl(int fd, unsigned long request, void *arg) override {
        EXPECT_EQ(fd, 7);

        if (request == VIDIOC_S_CTRL) {
            const auto *control = static_cast<const v4l2_control *>(arg);
            band_control_id_ = control->id;
            band_control_value_ = control->value;
            return 0;
        }

        if (request == VIDIOC_S_TUNER) {
            tuner_ = *static_cast<const v4l2_tuner *>(arg);
            return 0;
        }

        ADD_FAILURE() << "Unexpected V4L2 ioctl request: " << request;
        return -1;
    }

private:
    uint32_t band_control_id_ = 0;
    int band_control_value_ = -1;
    v4l2_tuner tuner_{};
};

TEST(V4l2Rtc6226BackendTest, SelectsOirtHardwareBandAndV4l2Range) {
    Rtc6226BackendHarness backend;

    ASSERT_TRUE(backend.configure_oirt_band());

    EXPECT_EQ(backend.band_control_id(), 0x0098F909u);
    EXPECT_EQ(backend.band_control_value(), 3);
    EXPECT_EQ(backend.tuner_range_low(), 1024000u);
    EXPECT_EQ(backend.tuner_range_high(), 1216000u);
}

}  // namespace
