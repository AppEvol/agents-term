//! `agentsterm-daemon desktop`: lets agents and people on the VM control the virtual desktop
//! of the running daemon.

use std::time::Duration;

use serde_json::{json, Value};

use crate::sys::config::{is_wildcard_host, load_config_if_exists};
use crate::sys::http_client::http_request;
use crate::sys::util::json_pretty;

const DESKTOP_CLI_USAGE: &str = "\
Usage: agentsterm-daemon desktop <command> [options]

Controls the virtual desktop that the AgentsTerm app shows live. Use it for browser and
GUI work the user should be able to watch.

Commands:
  start     Start the display and its browser (or reopen the browser if it was closed)
  stop      Stop the browser and the display
  status    Show the current state

Options:
  --size <W>x<H>   Screen size for 'start' when the desktop is not running (default 1280x720)
  --host <host>    Daemon host (default: from the daemon config)
  --port <port>    Daemon port (default: from the daemon config)

Prints the status as JSON. While the desktop runs it has:
  display, xauthority   Set DISPLAY and XAUTHORITY to these to open a GUI program on it
  browserDebugUrl       DevTools endpoint of the desktop's browser; attach browser tools to it
                        instead of launching another browser
";

/// How long the daemon may take to answer. Starting waits for the browser.
const REQUEST_TIMEOUT: Duration = Duration::from_secs(60);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum DesktopAction {
    Start,
    Stop,
    Status,
}

#[derive(Debug, PartialEq, Eq)]
struct DesktopCliArgs {
    action: DesktopAction,
    size: Option<(u16, u16)>,
    host: Option<String>,
    port: Option<u16>,
}

fn parse_size(value: &str) -> Option<(u16, u16)> {
    let (width, height) = value.split_once(['x', 'X'])?;
    Some((width.parse().ok()?, height.parse().ok()?))
}

/// Parses the `desktop` arguments. `Ok(None)` means help was asked for.
fn parse_desktop_cli_args(args: &[String]) -> Result<Option<DesktopCliArgs>, String> {
    if args.iter().any(|a| a == "-h" || a == "--help") {
        return Ok(None);
    }
    let action = match args.first().map(String::as_str) {
        Some("start") => DesktopAction::Start,
        Some("stop") => DesktopAction::Stop,
        Some("status") => DesktopAction::Status,
        Some(other) => return Err(format!("Unknown desktop command: {other}")),
        None => return Err("desktop needs a command: start, stop or status".to_string()),
    };
    let mut parsed = DesktopCliArgs {
        action,
        size: None,
        host: None,
        port: None,
    };
    let mut iter = args[1..].iter();
    while let Some(arg) = iter.next() {
        let (flag, inline) = match arg.split_once('=') {
            Some((flag, value)) if flag.starts_with("--") => (flag, Some(value.to_string())),
            _ => (arg.as_str(), None),
        };
        let known = match flag {
            "--host" | "--port" => true,
            "--size" => action == DesktopAction::Start,
            _ => false,
        };
        if !known {
            return Err(format!("Unknown argument for desktop: {arg}"));
        }
        let value = inline
            .or_else(|| iter.next().cloned())
            .filter(|v| !v.is_empty())
            .ok_or_else(|| format!("{flag} requires a value"))?;
        match flag {
            "--port" => {
                parsed.port = Some(
                    value
                        .parse::<u16>()
                        .ok()
                        .filter(|p| *p >= 1)
                        .ok_or_else(|| format!("Invalid --port value '{value}'"))?,
                );
            }
            "--host" => parsed.host = Some(value),
            _ => {
                parsed.size = Some(
                    parse_size(&value)
                        .ok_or_else(|| format!("Invalid --size value '{value}'; use WxH"))?,
                );
            }
        }
    }
    Ok(Some(parsed))
}

/// What to tell a person after a successful command, next to the JSON on stdout.
fn hint(action: DesktopAction, status: &Value) -> Option<String> {
    let text = |key: &str| status.get(key).and_then(Value::as_str);
    if action == DesktopAction::Stop || text("state") != Some("running") {
        return text("detail").map(str::to_string);
    }
    let mut lines = Vec::new();
    if let (Some(display), Some(xauthority)) = (text("display"), text("xauthority")) {
        lines.push(format!(
            "GUI programs: export DISPLAY={display} XAUTHORITY={xauthority}"
        ));
    }
    if let Some(url) = text("browserDebugUrl") {
        lines.push(format!("Browser DevTools endpoint: {url}"));
    }
    lines.extend(text("detail").map(str::to_string));
    Some(lines.join("\n"))
}

/// CLI entrypoint for `agentsterm-daemon desktop`. Returns the process exit code.
pub fn run_desktop_cli(args: &[String], default_port: u16) -> i32 {
    let parsed = match parse_desktop_cli_args(args) {
        Ok(Some(parsed)) => parsed,
        Ok(None) => {
            print!("{DESKTOP_CLI_USAGE}");
            return 0;
        }
        Err(err) => {
            eprintln!("ERROR: {err}\n\n{DESKTOP_CLI_USAGE}");
            return 2;
        }
    };
    let Some(cfg) = load_config_if_exists() else {
        eprintln!("ERROR: No daemon config found; is the daemon installed for this user?");
        return 1;
    };
    let host = parsed
        .host
        .or(cfg.host)
        .filter(|h| !is_wildcard_host(h))
        .unwrap_or_else(|| "127.0.0.1".to_string());
    let port = parsed.port.or(cfg.port).unwrap_or(default_port);

    let (method, path, body) = match parsed.action {
        DesktopAction::Status => ("GET", "/api/desktop", None),
        DesktopAction::Stop => ("POST", "/api/desktop/stop", None),
        DesktopAction::Start => {
            let (width, height) = parsed.size.unzip();
            (
                "POST",
                "/api/desktop/start",
                Some(json!({ "width": width, "height": height })),
            )
        }
    };
    let body = body.map(|b| b.to_string());
    let response = match http_request(
        method,
        &host,
        port,
        path,
        Some(&cfg.token),
        body.as_deref().map(str::as_bytes),
        REQUEST_TIMEOUT,
    ) {
        Ok(response) => response,
        Err(err) => {
            eprintln!("ERROR: Cannot reach the daemon at {host}:{port}: {err}");
            return 1;
        }
    };
    let reply = response.json().unwrap_or_default();
    if response.status != 200 {
        let error = reply
            .get("error")
            .and_then(Value::as_str)
            .unwrap_or_default();
        eprintln!("ERROR: {error} (HTTP {})", response.status);
        return 1;
    }
    if let Some(hint) = hint(parsed.action, &reply) {
        eprintln!("{hint}");
    }
    println!("{}", json_pretty(&reply));
    0
}

#[cfg(test)]
mod tests {
    use super::*;

    fn args(list: &[&str]) -> Vec<String> {
        list.iter().map(|s| (*s).to_string()).collect()
    }

    #[test]
    fn parses_commands_and_options() {
        let parsed =
            parse_desktop_cli_args(&args(&["start", "--size", "1920x1080", "--port=7599"]))
                .unwrap()
                .unwrap();
        assert_eq!(
            parsed,
            DesktopCliArgs {
                action: DesktopAction::Start,
                size: Some((1920, 1080)),
                host: None,
                port: Some(7599),
            }
        );
        assert_eq!(parse_desktop_cli_args(&args(&["stop", "--help"])), Ok(None));
    }

    #[test]
    fn rejects_what_it_does_not_understand() {
        for bad in [
            &[][..],
            &["restart"],
            &["start", "--size", "big"],
            &["start", "--size"],
            // The size only means something when starting.
            &["status", "--size", "800x600"],
            &["stop", "--port", "0"],
        ] {
            assert!(parse_desktop_cli_args(&args(bad)).is_err(), "{bad:?}");
        }
    }

    #[test]
    fn hint_tells_how_to_use_a_running_desktop() {
        let running = json!({
            "state": "running",
            "display": ":3",
            "xauthority": "/h/.agents-term/desktop/Xauthority",
            "browserDebugUrl": "http://127.0.0.1:9222",
        });
        let text = hint(DesktopAction::Start, &running).unwrap();
        assert!(text.contains("DISPLAY=:3 XAUTHORITY=/h/.agents-term/desktop/Xauthority"));
        assert!(text.contains("http://127.0.0.1:9222"));

        let unavailable = json!({ "state": "unavailable", "detail": "Install TigerVNC" });
        assert_eq!(
            hint(DesktopAction::Status, &unavailable).as_deref(),
            Some("Install TigerVNC")
        );
        assert_eq!(
            hint(DesktopAction::Stop, &json!({ "state": "stopped" })),
            None
        );
    }
}
