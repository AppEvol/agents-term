//! The virtual desktop against stand-ins for `Xvnc` and Chrome.
//!
//! The stand-ins speak the real protocols (RFB on a Unix socket, a listening DevTools port), so
//! these tests cover the daemon's supervision, stream and API. That the flags suit a real
//! TigerVNC is covered by the Docker VM E2E tests.

use crate::helpers::*;
use serde_json::{json, Value};
use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::thread;
use std::time::{Duration, Instant};

/// Answers a full update request with the whole screen and every incremental one with the
/// next 16x16 square, so each acknowledged update produces exactly one more tile. Pointer and
/// key events are appended to `fake-xvnc-input.log`.
const FAKE_XVNC: &str = r#"#!/usr/bin/env python3
import os, socket, struct, sys, threading

args = sys.argv
home = os.environ["HOME"]
if os.path.exists(os.path.join(home, "fake-xvnc-fail")):
    sys.stderr.write("vncext: created VNC server\n\nFatal server error:\n(EE) no fonts found\n")
    sys.exit(1)
sock_path = args[args.index("-rfbunixpath") + 1]
width, height = (int(v) for v in args[args.index("-geometry") + 1].split("x"))
with open(os.path.join(home, "fake-xvnc.pid"), "w") as f:
    f.write(str(os.getpid()))

def read(conn, n):
    data = b""
    while len(data) < n:
        chunk = conn.recv(n - len(data))
        if not chunk:
            raise ConnectionError
        data += chunk
    return data

def record(line):
    with open(os.path.join(home, "fake-xvnc-input.log"), "a") as f:
        f.write(line + "\n")

def serve(conn):
    try:
        conn.sendall(b"RFB 003.008\n")
        read(conn, 12)
        conn.sendall(bytes([1, 1]))
        read(conn, 1)
        conn.sendall(bytes(4))
        read(conn, 1)
        conn.sendall(struct.pack(">HH", width, height) + bytes(16) + struct.pack(">I", 4) + b"fake")
        updates = 0
        while True:
            kind = read(conn, 1)[0]
            if kind == 0:
                read(conn, 19)
            elif kind == 2:
                count = struct.unpack(">xH", read(conn, 3))[0]
                read(conn, 4 * count)
            elif kind == 3:
                if read(conn, 9)[0] == 0:
                    x, y, w, h = 0, 0, width, height
                else:
                    updates += 1
                    x, y, w, h = 16 * updates, 8, 16, 16
                pixel = bytes([(40 * updates) % 256, 128, 255 - updates, 0])
                conn.sendall(struct.pack(">BxHHHHHi", 0, 1, x, y, w, h, 0) + pixel * (w * h))
            elif kind == 4:
                down, keysym = struct.unpack(">BxxI", read(conn, 7))
                record("key %d 0x%x" % (down, keysym))
            elif kind == 5:
                record("pointer %d %d %d" % struct.unpack(">BHH", read(conn, 5)))
    except (ConnectionError, OSError):
        pass

server = socket.socket(socket.AF_UNIX)
server.bind(sock_path)
server.listen(8)
os.write(1, b"77\n")
while True:
    conn, _ = server.accept()
    threading.Thread(target=serve, args=(conn,), daemon=True).start()
"#;

/// Records how it was launched, then listens on the DevTools port like a browser would.
const FAKE_CHROME: &str = r#"#!/usr/bin/env python3
import json, os, signal, socket, sys, time

port = next(int(a.split("=", 1)[1]) for a in sys.argv if a.startswith("--remote-debugging-port="))
launch = {"args": sys.argv[1:], "display": os.environ.get("DISPLAY"),
          "xauthority": os.environ.get("XAUTHORITY"), "pid": os.getpid()}
path = os.path.join(os.environ["HOME"], "fake-chrome-launch.json")
with open(path + ".tmp", "w") as f:
    json.dump(launch, f)
os.rename(path + ".tmp", path)
if os.path.exists(os.path.join(os.environ["HOME"], "fake-chrome-slow")):
    time.sleep(1)
server = socket.socket()
server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
server.bind(("127.0.0.1", port))
server.listen(8)
signal.pause()
"#;

fn install_fake_desktop_programs(home: &Path) {
    let bin = home.join(".local/bin");
    fs::create_dir_all(&bin).unwrap();
    write_exec(&bin.join("Xvnc"), FAKE_XVNC);
    // Shadows a browser installed on the host, which must never start from a test.
    write_exec(&bin.join("google-chrome"), FAKE_CHROME);
}

fn start_desktop_daemon(home: &Path) -> TestDaemon {
    // Pick an ephemeral DevTools port per test daemon so parallel desktop tests never race on 9222.
    DaemonBuilder::new(home)
        .env("AGENTSTERM_DESKTOP_DEBUG_PORT", "0")
        .start()
}

fn desktop_dir(home: &Path) -> PathBuf {
    home.join(".agents-term/desktop")
}

fn process_exists(pid: u32) -> bool {
    // A killed process stays in /proc as a zombie until its parent reaps it.
    fs::read_to_string(format!("/proc/{pid}/stat"))
        .map(|stat| !stat.contains(") Z "))
        .unwrap_or(false)
}

fn wait_until(what: &str, mut condition: impl FnMut() -> bool) {
    let deadline = Instant::now() + Duration::from_secs(5);
    while !condition() {
        assert!(Instant::now() < deadline, "Timed out waiting until {what}");
        thread::sleep(Duration::from_millis(20));
    }
}

fn fake_xvnc_pid(home: &Path) -> u32 {
    fs::read_to_string(home.join("fake-xvnc.pid"))
        .unwrap()
        .trim()
        .parse()
        .unwrap()
}

fn chrome_launch(home: &Path) -> Value {
    serde_json::from_str(&fs::read_to_string(home.join("fake-chrome-launch.json")).unwrap())
        .unwrap()
}

#[derive(Debug, PartialEq, Eq)]
struct Tile {
    last: bool,
    screen: (u16, u16),
    rect: (u16, u16, u16, u16),
}

/// Reads one tile message and checks that its image is a JPEG.
fn read_tile(ws: &mut TestWsClient) -> Tile {
    let Some(TestWsFrame::Binary(message)) = ws.read_frame() else {
        panic!("expected a tile message");
    };
    let field = |i: usize| u16::from_be_bytes([message[i], message[i + 1]]);
    assert_eq!(message[0], 1, "message kind");
    assert_eq!(&message[14..16], &[0xFF, 0xD8], "the image must be a JPEG");
    Tile {
        last: message[1] & 1 == 1,
        screen: (field(2), field(4)),
        rect: (field(6), field(8), field(10), field(12)),
    }
}

fn desktop_event(ws: &mut TestWsClient, state: &str) -> Value {
    loop {
        let event = read_ws_event_of_type(ws, "desktop_status");
        if event["desktop"]["state"] == state {
            return event["desktop"].clone();
        }
    }
}

#[test]
fn desktop_starts_streams_with_acknowledged_updates_and_stops() {
    let home = make_temp_dir("agentsterm-desktop");
    install_fake_desktop_programs(&home);
    let daemon = start_desktop_daemon(&home);

    let (st, status) = daemon.api("GET", "/api/desktop", None);
    assert_eq!((st, status["state"].as_str()), (200, Some("stopped")));
    assert_eq!(
        TestWsClient::connect(daemon.port, "/api/desktop/stream", Some(&daemon.token)).err(),
        Some(409),
        "a stopped desktop has nothing to stream"
    );
    let (st, err) = daemon.json_api("POST", "/api/desktop/start", Some(json!({ "width": 10 })));
    assert_eq!(
        (st, err["code"].as_str()),
        (400, Some("desktop_invalid_size"))
    );

    // The workspace socket reports the desktop from the first snapshot on.
    let mut events = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).unwrap();
    let snapshot = read_ws_event_of_type(&mut events, "snapshot");
    assert_eq!(snapshot["desktop"]["state"], "stopped");

    let (st, running) = daemon.json_api("POST", "/api/desktop/start", None);
    assert_eq!(st, 200, "{running}");
    assert_eq!(running["state"], "running");
    assert_eq!(
        (running["width"].as_u64(), running["height"].as_u64()),
        (Some(1280), Some(720))
    );
    assert_eq!(running["display"], ":77");
    let debug_url = running["browserDebugUrl"].as_str().unwrap().to_string();
    assert!(debug_url.starts_with("http://127.0.0.1:"), "{debug_url}");
    desktop_event(&mut events, "starting");
    assert_eq!(desktop_event(&mut events, "running"), running);

    // The browser runs on the desktop's display with the desktop's own profile.
    let xauthority = desktop_dir(&home).join("Xauthority");
    let launch = chrome_launch(&home);
    assert_eq!(launch["display"], ":77");
    assert_eq!(launch["xauthority"].as_str(), xauthority.to_str());
    assert_eq!(running["xauthority"].as_str(), xauthority.to_str());
    let args: Vec<&str> = launch["args"]
        .as_array()
        .unwrap()
        .iter()
        .filter_map(Value::as_str)
        .collect();
    let profile = format!(
        "--user-data-dir={}",
        desktop_dir(&home).join("chrome-profile").display()
    );
    assert!(args.contains(&profile.as_str()), "{args:?}");
    assert!(args.contains(&"--password-store=basic"), "{args:?}");
    assert!(args.contains(&"--window-size=1280,720"), "{args:?}");
    let port_arg = format!(
        "--remote-debugging-port={}",
        debug_url.rsplit(':').next().unwrap()
    );
    assert!(args.contains(&port_arg.as_str()), "{args:?}");
    // Other users of the VM must not be able to read the cookie or reach the screen's socket.
    for (private, expected) in [(&xauthority, 0o600), (&desktop_dir(&home), 0o700)] {
        let mode = fs::metadata(private).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, expected, "{}", private.display());
    }

    assert_eq!(
        TestWsClient::connect(daemon.port, "/api/desktop/stream", None).err(),
        Some(401)
    );
    let mut stream =
        TestWsClient::connect(daemon.port, "/api/desktop/stream", Some(&daemon.token)).unwrap();
    let full_screen = Tile {
        last: true,
        screen: (1280, 720),
        rect: (0, 0, 1280, 720),
    };
    assert_eq!(read_tile(&mut stream), full_screen);

    // The display has more changes ready, but nothing is sent until the viewer has
    // acknowledged what it got. That is what keeps a slow connection from falling behind.
    stream
        .stream
        .set_read_timeout(Some(Duration::from_millis(400)))
        .unwrap();
    assert!(
        stream.read_frame().is_none(),
        "an update arrived before the acknowledgement"
    );
    stream
        .stream
        .set_read_timeout(Some(Duration::from_secs(5)))
        .unwrap();
    for n in 1..=3u16 {
        stream.send_binary(&[1]);
        let tile = read_tile(&mut stream);
        assert_eq!(
            tile,
            Tile {
                last: true,
                screen: (1280, 720),
                rect: (16 * n, 8, 16, 16)
            }
        );
    }

    // A second viewer starts with the whole screen and does not disturb the first.
    let mut second =
        TestWsClient::connect(daemon.port, "/api/desktop/stream", Some(&daemon.token)).unwrap();
    assert_eq!(read_tile(&mut second), full_screen);
    stream.send_binary(&[1]);
    assert_eq!(read_tile(&mut stream).rect, (64, 8, 16, 16));

    // Taps and keys go to the display in the order they were sent, and at once: the first
    // viewer has an update it has not acknowledged, and the display must not wait for that.
    // Only the viewer that sent them acts; messages that are not input are skipped.
    let input: [&[u8]; 6] = [
        &[2, 1, 0x01, 0x2C, 0, 2],
        &[2, 0, 0x01, 0x2C, 0, 2],
        &[3, 1, 0, 0, 0, 0x41],
        &[7, 7, 7],
        &[3, 0, 0, 0, 0, 0x41],
        &[3, 1, 0x01, 0, 0x20, 0xAC],
    ];
    for message in input {
        stream.send_binary(message);
    }
    let input_log = home.join("fake-xvnc-input.log");
    let expected = "pointer 1 300 2\npointer 0 300 2\nkey 1 0x41\nkey 0 0x41\nkey 1 0x10020ac\n";
    wait_until("the display got the input", || {
        fs::read_to_string(&input_log).is_ok_and(|log| log.len() >= expected.len())
    });
    assert_eq!(fs::read_to_string(&input_log).unwrap(), expected);
    // The stream goes on as before.
    stream.send_binary(&[1]);
    assert_eq!(read_tile(&mut stream).rect, (80, 8, 16, 16));

    // Starting a running desktop changes nothing, whatever size is asked for.
    let (st, again) = daemon.json_api(
        "POST",
        "/api/desktop/start",
        Some(json!({ "width": 800, "height": 600 })),
    );
    assert_eq!((st, &again), (200, &running));

    // The CLI is how agents reach the same API.
    let cli = Command::new(bin_path())
        .args(["desktop", "status", "--port", &daemon.port.to_string()])
        .env("HOME", &*home)
        .env_remove("AGENTSTERM_HOME")
        .output()
        .unwrap();
    assert!(
        cli.status.success(),
        "{}",
        String::from_utf8_lossy(&cli.stderr)
    );
    assert_eq!(
        serde_json::from_slice::<Value>(&cli.stdout).unwrap(),
        running
    );
    assert!(String::from_utf8_lossy(&cli.stderr).contains("DISPLAY=:77"));

    let xvnc_pid = fake_xvnc_pid(&home);
    let chrome_pid = launch["pid"].as_u64().unwrap() as u32;
    let (st, stopped) = daemon.json_api("POST", "/api/desktop/stop", None);
    assert_eq!((st, stopped["state"].as_str()), (200, Some("stopped")));
    assert_eq!(
        desktop_event(&mut events, "stopped")["display"],
        Value::Null
    );
    assert!(!process_exists(xvnc_pid) && !process_exists(chrome_pid));
    assert!(!xauthority.exists() && !desktop_dir(&home).join("rfb.sock").exists());
    // Both viewers are told that the stream is over, including the one that had not
    // acknowledged its last update.
    for viewer in [&mut stream, &mut second] {
        assert!(matches!(viewer.read_frame(), Some(TestWsFrame::Close)));
    }
}

#[test]
fn desktop_start_failure_reports_what_the_display_server_said() {
    let home = make_temp_dir("agentsterm-desktop-fail");
    install_fake_desktop_programs(&home);
    fs::write(home.join("fake-xvnc-fail"), "").unwrap();
    let daemon = start_desktop_daemon(&home);

    let (st, err) = daemon.json_api("POST", "/api/desktop/start", None);
    assert_eq!(
        (st, err["code"].as_str()),
        (500, Some("desktop_start_failed"))
    );
    let message = err["error"].as_str().unwrap();
    assert!(message.contains("no fonts found"), "{message}");

    // The reason stays visible for whoever opens the desktop next, and a retry can succeed.
    let (_, status) = daemon.api("GET", "/api/desktop", None);
    assert_eq!(status["state"], "stopped");
    assert_eq!(status["detail"].as_str(), Some(message));
    fs::remove_file(home.join("fake-xvnc-fail")).unwrap();
    let (st, running) = daemon.json_api("POST", "/api/desktop/start", None);
    assert_eq!((st, running["state"].as_str()), (200, Some("running")));
    assert_eq!(running["detail"], Value::Null);
}

#[test]
fn desktop_does_not_outlive_the_daemon_and_a_killed_daemons_desktop_is_replaced() {
    let home = make_temp_dir("agentsterm-desktop-orphan");
    install_fake_desktop_programs(&home);

    // A daemon that is killed cannot stop its desktop.
    let mut killed = start_desktop_daemon(&home);
    let (st, _) = killed.json_api("POST", "/api/desktop/start", None);
    assert_eq!(st, 200);
    let (orphan_xvnc, orphan_chrome) = (
        fake_xvnc_pid(&home),
        chrome_launch(&home)["pid"].as_u64().unwrap() as u32,
    );
    killed.child.kill().unwrap();
    killed.child.wait().unwrap();
    drop(killed);
    assert!(
        process_exists(orphan_xvnc) && process_exists(orphan_chrome),
        "orphan_xvnc={orphan_xvnc} ({}), orphan_chrome={orphan_chrome} ({})",
        process_exists(orphan_xvnc),
        process_exists(orphan_chrome)
    );

    // The next daemon removes what is left before it starts its own. Otherwise the old
    // browser would take over the new launch of the same profile.
    let daemon = start_desktop_daemon(&home);
    let (st, running) = daemon.json_api("POST", "/api/desktop/start", None);
    assert_eq!(
        (st, running["state"].as_str()),
        (200, Some("running")),
        "{running}"
    );
    wait_until("the leftover desktop is gone", || {
        !process_exists(orphan_xvnc) && !process_exists(orphan_chrome)
    });
    let (xvnc, chrome) = (
        fake_xvnc_pid(&home),
        chrome_launch(&home)["pid"].as_u64().unwrap() as u32,
    );
    assert!(
        xvnc != orphan_xvnc && process_exists(xvnc) && process_exists(chrome),
        "orphan_xvnc={orphan_xvnc}, xvnc={xvnc} ({}), chrome={chrome} ({})",
        process_exists(xvnc),
        process_exists(chrome)
    );

    // A daemon that shuts down normally takes its desktop with it.
    drop(daemon);
    wait_until("the desktop stopped with the daemon", || {
        !process_exists(xvnc) && !process_exists(chrome)
    });
}

#[test]
fn desktop_start_finishes_even_when_the_client_hangs_up() {
    use std::io::Write;
    let home = make_temp_dir("agentsterm-desktop-hangup");
    install_fake_desktop_programs(&home);
    // The browser takes a second to come up, so the request is still running when it is cut.
    fs::write(home.join("fake-chrome-slow"), "").unwrap();
    let daemon = start_desktop_daemon(&home);

    let mut request = std::net::TcpStream::connect(("127.0.0.1", daemon.port)).unwrap();
    write!(
        request,
        "POST /api/desktop/start HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer {}\r\nContent-Length: 0\r\n\r\n",
        daemon.token
    )
    .unwrap();
    wait_until("the start is under way", || {
        daemon.api("GET", "/api/desktop", None).1["state"] == "starting"
    });
    drop(request);

    // A start that was abandoned halfway would stay "starting" for good, with a display and
    // a browser that nothing supervises.
    wait_until("the desktop is running", || {
        daemon.api("GET", "/api/desktop", None).1["state"] == "running"
    });
    let (xvnc, chrome) = (
        fake_xvnc_pid(&home),
        chrome_launch(&home)["pid"].as_u64().unwrap() as u32,
    );
    let (st, stopped) = daemon.json_api("POST", "/api/desktop/stop", None);
    assert_eq!((st, stopped["state"].as_str()), (200, Some("stopped")));
    assert!(!process_exists(xvnc) && !process_exists(chrome));
}
