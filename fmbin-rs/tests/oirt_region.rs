use fmbin::radio::config::{StartupRegion, parse_startup_config};
use fmbin::radio::region::{get_region_profile, snap_oirt_frequency_khz};

#[test]
fn parses_oirt_startup_configuration_for_rtc6226() {
    let args = [
        "enable",
        "freq=65900",
        "region=oirt",
        "spacing=100",
        "stereo=1",
        "soft_mute=1",
        "antenna=0",
        "af=0",
    ];
    let config = parse_startup_config(&args).expect("OIRT config should parse");
    assert_eq!(config.region, StartupRegion::Oirt);
    assert_eq!(config.frequency_khz, 65_900);
    assert_eq!(config.spacing_khz, 100);
}

#[test]
fn rejects_30_khz_as_hardware_spacing_even_for_oirt() {
    let args = [
        "enable",
        "freq=65900",
        "region=oirt",
        "spacing=30",
        "stereo=1",
        "soft_mute=1",
        "antenna=0",
        "af=0",
    ];
    assert!(parse_startup_config(&args).is_err());
}

#[test]
fn oirt_profile_uses_historical_band_edges_and_deemphasis() {
    let profile = get_region_profile(StartupRegion::Oirt);
    assert_eq!(profile.lower_frequency_khz, 65_900);
    assert_eq!(profile.upper_frequency_khz, 74_000);
    assert_eq!(profile.emphasis, 0); // 75 us
    assert_eq!(profile.rds_standard, 1); // RDS enabled
}

#[test]
fn snaps_only_to_the_30_khz_oirt_channel_grid() {
    assert_eq!(snap_oirt_frequency_khz(65_900), 65_900);
    assert_eq!(snap_oirt_frequency_khz(65_914), 65_900);
    assert_eq!(snap_oirt_frequency_khz(65_915), 65_930);
    assert_eq!(snap_oirt_frequency_khz(73_999), 74_000);
    assert_eq!(snap_oirt_frequency_khz(65_000), 65_900);
}
