use crate::backend::{Backend, BackendKind};
use crate::protocol::state::Response;
use crate::radio::config::{
    SignalThreshold, StartupRegion, parse_spacing_khz, parse_startup_config,
};
use crate::sys::android::set_audio_force_use;

const RESPONSE_OK: &str = "ok";
const ERR_NO_ARG: &str = "ERR_IVD_FRQ";
const ERR_INVALID_CONFIG: &str = "ERR_IVD_CFG";
const ERR_UNKNOWN: &str = "ERR_UNK_CMD";
const ERR_UNSUPPORTED: &str = "ERR_UNSUPPORTED";

fn parse_int_arg(args: &[&str], index: usize) -> Option<i32> {
    args.get(index).and_then(|s| s.trim().parse::<i32>().ok())
}

fn parse_bool_arg(args: &[&str], index: usize) -> Option<bool> {
    match args.get(index)?.trim() {
        "0" | "false" => Some(false),
        "1" | "true" => Some(true),
        _ => None,
    }
}

fn parse_power_mode_arg(value: &str) -> Option<bool> {
    match value {
        "low" | "true" => Some(true),
        "high" | "normal" | "false" => Some(false),
        _ => None,
    }
}

fn map_backend_result(res: Result<(), &'static str>) -> Response {
    match res {
        Ok(()) => Response::ok(RESPONSE_OK),
        Err(err) => Response::err(err),
    }
}

pub trait CommandHost {
    fn backend(&self) -> Option<&dyn Backend>;
    fn shutdown_backend(&self);
}

pub fn route_command(request: &str, host: &dyn CommandHost) -> Response {
    let args: Vec<&str> = request.split(' ').filter(|s| !s.is_empty()).collect();

    let Some(&cmd) = args.first() else {
        return Response::err(ERR_UNKNOWN);
    };

    match cmd {
        "init" => {
            let Some(backend) = host.backend() else {
                return Response::err(ERR_UNSUPPORTED);
            };

            map_backend_result(backend.init())
        }
        "enable" => {
            let config = match parse_startup_config(&args) {
                Ok(cfg) => cfg,
                Err(err) => {
                    eprintln!("srv/enable : invalid config: {err}");
                    return Response::err(ERR_INVALID_CONFIG);
                }
            };

            let Some(backend) = host.backend() else {
                return Response::err(ERR_UNSUPPORTED);
            };

            if config.region == StartupRegion::Oirt && backend.kind() != BackendKind::V4l2Rtc6226 {
                return Response::err(ERR_UNSUPPORTED);
            }

            map_backend_result(backend.enable(&config))
        }
        "disable" => {
            let Some(backend) = host.backend() else {
                return Response::err(ERR_UNSUPPORTED);
            };

            map_backend_result(backend.disable())
        }
        "shutdown" | "exit" => {
            host.shutdown_backend();
            Response::ok(RESPONSE_OK)
        }
        "setfreq" => {
            if args.len() < 2 {
                return Response::err(ERR_NO_ARG);
            }

            let Some(backend) = host.backend() else {
                return Response::err(ERR_UNSUPPORTED);
            };

            let Some(freq) = parse_int_arg(&args, 1).filter(|freq| *freq >= 0) else {
                return Response::err(ERR_INVALID_CONFIG);
            };
            map_backend_result(backend.set_frequency(freq as u32))
        }
        "jump" => {
            if args.len() < 2 {
                return Response::err(ERR_NO_ARG);
            }

            let Some(backend) = host.backend() else {
                return Response::err(ERR_UNSUPPORTED);
            };

            let Some(direction @ (-1 | 1)) = parse_int_arg(&args, 1) else {
                return Response::err(ERR_INVALID_CONFIG);
            };

            match backend.jump(direction) {
                Ok(freq) => Response::ok(freq.to_string()),
                Err(err) => Response::err(err),
            }
        }
        "seekhw" => {
            if args.len() < 2 {
                return Response::err(ERR_NO_ARG);
            }

            let Some(backend) = host.backend() else {
                return Response::err(ERR_UNSUPPORTED);
            };

            let Some(direction @ (-1 | 1)) = parse_int_arg(&args, 1) else {
                return Response::err(ERR_INVALID_CONFIG);
            };
            map_backend_result(backend.seek(direction))
        }
        "power_mode" => {
            if args.len() < 2 {
                return Response::err(ERR_NO_ARG);
            }

            let Some(backend) = host.backend() else {
                return Response::err(ERR_UNSUPPORTED);
            };

            let Some(low_power) = parse_power_mode_arg(args[1]) else {
                return Response::err(ERR_INVALID_CONFIG);
            };
            map_backend_result(backend.set_power_mode(low_power))
        }
        "set_stereo" => {
            if args.len() < 2 {
                return Response::err(ERR_NO_ARG);
            }

            let Some(backend) = host.backend() else {
                return Response::err(ERR_UNSUPPORTED);
            };

            let Some(stereo) = parse_bool_arg(&args, 1) else {
                return Response::err(ERR_INVALID_CONFIG);
            };
            map_backend_result(backend.set_stereo(stereo))
        }
        "set_antenna" => {
            if args.len() < 2 {
                return Response::err(ERR_NO_ARG);
            }

            let Some(backend) = host.backend() else {
                return Response::err(ERR_UNSUPPORTED);
            };

            let Some(antenna) = parse_int_arg(&args, 1) else {
                return Response::err(ERR_INVALID_CONFIG);
            };
            map_backend_result(backend.set_antenna(antenna))
        }
        "set_region" => {
            if args.len() < 2 {
                return Response::err(ERR_NO_ARG);
            }

            let Some(region) = StartupRegion::parse(args[1]) else {
                return Response::err(ERR_INVALID_CONFIG);
            };

            let Some(backend) = host.backend() else {
                return Response::err(ERR_UNSUPPORTED);
            };

            if region == StartupRegion::Oirt && backend.kind() != BackendKind::V4l2Rtc6226 {
                return Response::err(ERR_UNSUPPORTED);
            }

            map_backend_result(backend.set_region(region))
        }
        "set_spacing" => {
            if args.len() < 2 {
                return Response::err(ERR_NO_ARG);
            }

            let Some(spacing_khz) = parse_spacing_khz(args[1]) else {
                return Response::err(ERR_INVALID_CONFIG);
            };

            let Some(backend) = host.backend() else {
                return Response::err(ERR_UNSUPPORTED);
            };

            map_backend_result(backend.set_spacing(spacing_khz))
        }
        "searchhw" => {
            let Some(backend) = host.backend() else {
                return Response::err(ERR_UNSUPPORTED);
            };

            map_backend_result(backend.search())
        }
        "search_cancel" => {
            let Some(backend) = host.backend() else {
                return Response::err(ERR_UNSUPPORTED);
            };

            map_backend_result(backend.cancel_search())
        }
        "auto_af" => {
            if args.len() < 2 {
                return Response::err(ERR_NO_ARG);
            }

            let Some(backend) = host.backend() else {
                return Response::err(ERR_UNSUPPORTED);
            };

            let Some(enabled) = parse_bool_arg(&args, 1) else {
                return Response::err(ERR_INVALID_CONFIG);
            };
            map_backend_result(backend.set_auto_af(enabled))
        }
        "slimbus" => {
            if args.len() < 2 {
                return Response::err(ERR_NO_ARG);
            }

            let Some(backend) = host.backend() else {
                return Response::err(ERR_UNSUPPORTED);
            };

            let Some(enabled) = parse_bool_arg(&args, 1) else {
                return Response::err(ERR_INVALID_CONFIG);
            };
            map_backend_result(backend.set_slimbus(enabled))
        }
        "set_soft_mute" => {
            if args.len() != 2 || (args[1] != "0" && args[1] != "1") {
                return Response::err(ERR_INVALID_CONFIG);
            }

            let Some(backend) = host.backend() else {
                return Response::err(ERR_UNSUPPORTED);
            };

            map_backend_result(backend.set_soft_mute(args[1] == "1"))
        }
        "set_notch_filter" => {
            let mode = match args.as_slice() {
                [_, "0"] => 0,
                [_, "1"] => 1,
                [_, "2"] => 2,
                _ => return Response::err(ERR_INVALID_CONFIG),
            };

            let Some(backend) = host.backend() else {
                return Response::err(ERR_UNSUPPORTED);
            };

            map_backend_result(backend.set_notch_filter(mode))
        }
        "set_signal_threshold" => {
            let Some(threshold) = (args.len() == 2)
                .then(|| SignalThreshold::parse(args[1]))
                .flatten()
            else {
                return Response::err(ERR_INVALID_CONFIG);
            };

            let Some(backend) = host.backend() else {
                return Response::err(ERR_UNSUPPORTED);
            };

            map_backend_result(backend.set_signal_threshold(threshold))
        }
        "set_volume" => {
            if args.len() < 2 {
                return Response::err(ERR_NO_ARG);
            }

            let Some(backend) = host.backend() else {
                return Response::err(ERR_UNSUPPORTED);
            };

            let Some(volume) = parse_int_arg(&args, 1) else {
                return Response::err(ERR_INVALID_CONFIG);
            };
            map_backend_result(backend.set_volume(volume))
        }
        "set_force_use" => {
            if args.len() < 3 {
                return Response::err(ERR_NO_ARG);
            }

            let (Some(usage), Some(config)) = (parse_int_arg(&args, 1), parse_int_arg(&args, 2))
            else {
                return Response::err(ERR_INVALID_CONFIG);
            };

            map_backend_result(set_audio_force_use(usage, config))
        }
        _ => Response::err(ERR_UNKNOWN),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct NoBackend;

    impl CommandHost for NoBackend {
        fn backend(&self) -> Option<&dyn Backend> {
            None
        }

        fn shutdown_backend(&self) {}
    }

    #[test]
    fn malformed_numeric_commands_are_rejected_instead_of_defaulted() {
        let host = NoBackend;
        for command in [
            "set_region nope",
            "set_spacing nope",
            "set_soft_mute 2",
            "set_notch_filter 3",
            "set_signal_threshold nope",
            "set_force_use 1 nope",
        ] {
            let response = route_command(command, &host);
            assert!(
                !response.ok && response.data == ERR_INVALID_CONFIG,
                "command={command:?}, response={response:?}"
            );
        }

        assert_eq!(parse_int_arg(&["setfreq", "nope"], 1), None);
        assert_eq!(parse_int_arg(&["setfreq", "-1"], 1), Some(-1));
        assert_eq!(parse_bool_arg(&["set_stereo", "2"], 1), None);
        assert_eq!(parse_bool_arg(&["set_stereo", "1"], 1), Some(true));
        assert_eq!(parse_bool_arg(&["set_stereo", "true"], 1), Some(true));
        assert_eq!(parse_bool_arg(&["set_stereo", "false"], 1), Some(false));
        assert_eq!(parse_power_mode_arg("low"), Some(true));
        assert_eq!(parse_power_mode_arg("true"), Some(true));
        assert_eq!(parse_power_mode_arg("normal"), Some(false));
        assert_eq!(parse_power_mode_arg("false"), Some(false));
        assert_eq!(parse_power_mode_arg("medium"), None);
    }

    #[test]
    fn valid_numeric_command_reaches_backend_lookup() {
        let host = NoBackend;
        let response = route_command("set_volume 15", &host);
        assert_eq!(response, Response::err(ERR_UNSUPPORTED));
    }
}
