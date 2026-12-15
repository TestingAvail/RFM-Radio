use crate::radio::config::StartupRegion;

pub const FM_EMPHASIS_75_US: i32 = 0;
pub const FM_EMPHASIS_50_US: i32 = 1;

pub const FM_RDS_STANDARD_RBDS: i32 = 0;
pub const FM_RDS_STANDARD_RDS: i32 = 1;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct RegionProfile {
    pub lower_frequency_khz: u32,
    pub upper_frequency_khz: u32,
    pub emphasis: i32,
    pub rds_standard: i32,
    pub legacy_band: i32,
    pub helium_region: i32,
}

const EUROPE_PROFILE: RegionProfile = RegionProfile {
    lower_frequency_khz: 87_500,
    upper_frequency_khz: 108_000,
    emphasis: FM_EMPHASIS_50_US,
    rds_standard: FM_RDS_STANDARD_RDS,
    legacy_band: 1,
    helium_region: 1,
};

const UNITED_STATES_PROFILE: RegionProfile = RegionProfile {
    lower_frequency_khz: 87_500,
    upper_frequency_khz: 108_000,
    emphasis: FM_EMPHASIS_75_US,
    rds_standard: FM_RDS_STANDARD_RBDS,
    legacy_band: 1,
    helium_region: 0,
};

const JAPAN_PROFILE: RegionProfile = RegionProfile {
    lower_frequency_khz: 76_000,
    upper_frequency_khz: 95_000,
    emphasis: FM_EMPHASIS_50_US,
    rds_standard: FM_RDS_STANDARD_RDS,
    legacy_band: 2,
    helium_region: 2,
};

const OIRT_PROFILE: RegionProfile = RegionProfile {
    lower_frequency_khz: 65_900,
    upper_frequency_khz: 74_000,
    emphasis: FM_EMPHASIS_50_US,
    // RTC6226 can receive RDS in OIRT; do not disable RDS merely because
    // this region uses a different frequency raster.
    rds_standard: FM_RDS_STANDARD_RDS,
    legacy_band: 5,
    helium_region: 1,
};

const JAPAN_WIDE_PROFILE: RegionProfile = RegionProfile {
    lower_frequency_khz: 76_000,
    upper_frequency_khz: 108_000,
    emphasis: FM_EMPHASIS_50_US,
    rds_standard: FM_RDS_STANDARD_RDS,
    legacy_band: 3,
    helium_region: 3,
};

pub const fn get_region_profile(region: StartupRegion) -> &'static RegionProfile {
    match region {
        StartupRegion::Europe => &EUROPE_PROFILE,
        StartupRegion::UnitedStates => &UNITED_STATES_PROFILE,
        StartupRegion::Japan => &JAPAN_PROFILE,
        StartupRegion::JapanWide => &JAPAN_WIDE_PROFILE,
        StartupRegion::Oirt => &OIRT_PROFILE,
    }
}

pub const fn snap_oirt_frequency_khz(frequency_khz: u32) -> u32 {
    let clamped = if frequency_khz < 65_900 {
        65_900
    } else if frequency_khz > 74_000 {
        74_000
    } else {
        frequency_khz
    };
    let index = (clamped - 65_900 + 15) / 30;
    let snapped = 65_900 + index * 30;
    if snapped > 74_000 { 74_000 } else { snapped }
}

/// OIRT channel raster: 30 kHz, anchored at 65.900 MHz.
pub const OIRT_CHANNEL_STEP_KHZ: u32 = 30;

/// Move to the adjacent OIRT channel after normalizing the input to the OIRT raster.
/// The band edges are inclusive and stepping beyond an edge stays on that edge.
pub const fn step_oirt_frequency_khz(frequency_khz: u32, direction: i32) -> u32 {
    let current = snap_oirt_frequency_khz(frequency_khz);
    if direction >= 0 {
        let next = current + OIRT_CHANNEL_STEP_KHZ;
        if next > OIRT_PROFILE.upper_frequency_khz {
            OIRT_PROFILE.upper_frequency_khz
        } else {
            next
        }
    } else if current < OIRT_PROFILE.lower_frequency_khz + OIRT_CHANNEL_STEP_KHZ {
        OIRT_PROFILE.lower_frequency_khz
    } else {
        current - OIRT_CHANNEL_STEP_KHZ
    }
}

pub const fn clamp_frequency_to_region(profile: &RegionProfile, frequency_khz: u32) -> u32 {
    if frequency_khz < profile.lower_frequency_khz {
        profile.lower_frequency_khz
    } else if frequency_khz > profile.upper_frequency_khz {
        profile.upper_frequency_khz
    } else {
        frequency_khz
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn oirt_raster_has_271_inclusive_channels() {
        assert_eq!(OIRT_PROFILE.lower_frequency_khz, 65_900);
        assert_eq!(OIRT_PROFILE.upper_frequency_khz, 74_000);
        assert_eq!(
            (OIRT_PROFILE.upper_frequency_khz - OIRT_PROFILE.lower_frequency_khz)
                / OIRT_CHANNEL_STEP_KHZ
                + 1,
            271
        );
    }

    #[test]
    fn oirt_snap_uses_30_khz_raster_anchored_at_65900() {
        assert_eq!(snap_oirt_frequency_khz(65_900), 65_900);
        assert_eq!(snap_oirt_frequency_khz(65_914), 65_900);
        assert_eq!(snap_oirt_frequency_khz(65_915), 65_930);
        assert_eq!(snap_oirt_frequency_khz(66_000), 65_990);
        assert_eq!(snap_oirt_frequency_khz(73_999), 74_000);
        assert_eq!(snap_oirt_frequency_khz(80_000), 74_000);
    }

    #[test]
    fn oirt_step_moves_exactly_one_channel_and_clamps_at_edges() {
        assert_eq!(step_oirt_frequency_khz(65_900, 1), 65_930);
        assert_eq!(step_oirt_frequency_khz(65_930, 1), 65_960);
        assert_eq!(step_oirt_frequency_khz(65_960, -1), 65_930);
        assert_eq!(step_oirt_frequency_khz(65_900, -1), 65_900);
        assert_eq!(step_oirt_frequency_khz(74_000, 1), 74_000);
        assert_eq!(step_oirt_frequency_khz(74_000, -1), 73_970);
    }
}
