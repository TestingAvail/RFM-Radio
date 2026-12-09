#include <gtest/gtest.h>

#include "oirt_channel_plan.h"

TEST(OirtChannelPlanTest, ExposesTheHistoricalBandAndGrid) {
    EXPECT_EQ(kOirtRfLowerLimitKhz, 65800u);
    EXPECT_EQ(kOirtFirstChannelKhz, 65900u);
    EXPECT_EQ(kOirtLastChannelKhz, 74000u);
    EXPECT_EQ(kOirtChannelSpacingKhz, 30u);
    EXPECT_EQ(kOirtChannelCount, 271);
}

TEST(OirtChannelPlanTest, EveryValidChannelIsExactlyThirtyKhzApart) {
    for (int index = 0; index < kOirtChannelCount; ++index) {
        const uint32_t frequency = oirt_channel_frequency_khz(index);
        EXPECT_EQ(oirt_channel_index(frequency), index);
    }
    EXPECT_EQ(oirt_channel_frequency_khz(0), 65900u);
    EXPECT_EQ(oirt_channel_frequency_khz(270), 74000u);
    EXPECT_EQ(oirt_channel_frequency_khz(-1), 0u);
    EXPECT_EQ(oirt_channel_frequency_khz(271), 0u);
}

TEST(OirtChannelPlanTest, EveryChannelIsRepresentableByRtc6226TenKhzTuningStep) {
    constexpr uint32_t kRtc6226TuneStepKhz = 10;
    for (int index = 0; index < kOirtChannelCount; ++index) {
        const uint32_t frequency = oirt_channel_frequency_khz(index);
        EXPECT_EQ(frequency % kRtc6226TuneStepKhz, 0u);
    }
}

TEST(OirtChannelPlanTest, RejectsGuardAndOffGridFrequencies) {
    EXPECT_EQ(oirt_channel_index(65800), -1);
    EXPECT_EQ(oirt_channel_index(65910), -1);
    EXPECT_EQ(oirt_channel_index(74010), -1);
}

TEST(OirtChannelPlanTest, SnapsToNearestSelectableChannel) {
    EXPECT_EQ(snap_oirt_frequency_khz(64000), 65900u);
    EXPECT_EQ(snap_oirt_frequency_khz(65914), 65900u);
    EXPECT_EQ(snap_oirt_frequency_khz(65916), 65930u);
    EXPECT_EQ(snap_oirt_frequency_khz(73999), 74000u);
    EXPECT_EQ(snap_oirt_frequency_khz(76000), 74000u);
}
