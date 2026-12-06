#pragma once

#include <stdint.h>

// Historical OIRT/CCIR-I selectable channel centres. The RF band edge at
// 65.8 MHz is a guard boundary; the first channel centre is 65.9 MHz.
constexpr uint32_t kOirtRfLowerLimitKhz = 65800;
constexpr uint32_t kOirtFirstChannelKhz = 65900;
constexpr uint32_t kOirtLastChannelKhz = 74000;
constexpr uint32_t kOirtChannelSpacingKhz = 30;
constexpr int kOirtChannelCount =
        static_cast<int>((kOirtLastChannelKhz - kOirtFirstChannelKhz) / kOirtChannelSpacingKhz) + 1;

constexpr uint32_t oirt_channel_frequency_khz(int index) {
    return index < 0 || index >= kOirtChannelCount
            ? 0
            : kOirtFirstChannelKhz + static_cast<uint32_t>(index) * kOirtChannelSpacingKhz;
}

constexpr int oirt_channel_index(uint32_t frequency_khz) {
    return frequency_khz < kOirtFirstChannelKhz ||
                   frequency_khz > kOirtLastChannelKhz ||
                   (frequency_khz - kOirtFirstChannelKhz) % kOirtChannelSpacingKhz != 0
            ? -1
            : static_cast<int>((frequency_khz - kOirtFirstChannelKhz) / kOirtChannelSpacingKhz);
}

constexpr int nearest_oirt_channel_index(uint32_t frequency_khz) {
    const uint32_t clamped = frequency_khz < kOirtFirstChannelKhz
            ? kOirtFirstChannelKhz
            : (frequency_khz > kOirtLastChannelKhz ? kOirtLastChannelKhz : frequency_khz);
    return static_cast<int>(
            (clamped - kOirtFirstChannelKhz + kOirtChannelSpacingKhz / 2) /
            kOirtChannelSpacingKhz
    );
}

constexpr uint32_t snap_oirt_frequency_khz(uint32_t frequency_khz) {
    return oirt_channel_frequency_khz(nearest_oirt_channel_index(frequency_khz));
}

static_assert(kOirtChannelCount == 271);
static_assert(oirt_channel_index(65900) == 0);
static_assert(oirt_channel_index(74000) == 270);
static_assert(oirt_channel_index(65910) == -1);
