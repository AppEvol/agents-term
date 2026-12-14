//! Shared daemon process lifecycle builder and handle for integration tests.

use super::http;
use serde_json::{json, Value};
use std::ffi::OsString;
use std::fs;
use std::io::{BufRead, BufReader, Read};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::thread;
use std::time::{Duration, Instant};

pub struct DaemonBuilder {
    home: PathBuf,
    app_home: Option<PathBuf>,
    extra_bin: Option<PathBuf>,
    isolate_path: bool,
    extra_args: Vec<OsString>,
    extra_envs: Vec<(OsString, OsString)>,
    include_trace_args: bool,
    remove_home_on_drop: bool,
    assert_timestamp: bool,
}

impl DaemonBuilder {
    pub fn new(home: impl Into<PathBuf>) -> Self {
        Self {
            home: home.into(),
            app_home: None,
            extra_bin: None,
            isolate_path: false,
            extra_args: Vec::new(),
            extra_envs: Vec::new(),
            include_trace_args: true,
            remove_home_on_drop: false,
            assert_timestamp: true,
        }
    }

    pub fn app_home(mut self, path: impl Into<PathBuf>) -> Self {
        self.app_home = Some(path.into());
        self
    }

    pub fn app_home_opt(mut self, path: Option<&Path>) -> Self {
        self.app_home = path.map(Path::to_path_buf);
        self
    }

    pub fn extra_bin(mut self, path: impl Into<PathBuf>) -> Self {
        self.extra_bin = Some(path.into());
        self
    }

    pub fn extra_bin_opt(mut self, path: Option<&Path>) -> Self {
        self.extra_bin = path.map(Path::to_path_buf);
        self
    }

    pub fn isolate_path(mut self, isolate: bool) -> Self {
        self.isolate_path = isolate;
        self
    }

    pub fn extra_args<I, S>(mut self, args: I) -> Self
    where
        I: IntoIterator<Item = S>,
        S: Into<OsString>,
    {
        self.extra_args = args.into_iter().map(Into::into).collect();
        self
    }

    pub fn env(mut self, key: impl Into<OsString>, value: impl Into<OsString>) -> Self {
        self.extra_envs.push((key.into(), value.into()));
        self
    }

    pub fn with_trace_args(mut self, include: bool) -> Self {
        self.include_trace_args = include;
        self
    }

    pub fn remove_home_on_drop(mut self, remove: bool) -> Self {
        self.remove_home_on_drop = remove;
        self
    }

    pub fn assert_timestamp(mut self, assert_ts: bool) -> Self {
        self.assert_timestamp = assert_ts;
        self
    }

    pub fn start(self) -> TestDaemon {
        super::stub_host_clis(&self.home, self.extra_bin.as_deref());
        let port = super::free_port();
        let mut cmd = Command::new(super::bin_path());
        cmd.args(["serve", "--host", "127.0.0.1", "--port", &port.to_string()]);
        if self.include_trace_args {
            cmd.args(super::trace_args());
        }
        cmd.args(&self.extra_args)
            .env("HOME", &self.home)
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        for (k, v) in &self.extra_envs {
            cmd.env(k, v);
        }

        if let Some(ref app_home) = self.app_home {
            cmd.env("AGENTSTERM_HOME", app_home);
        } else {
            cmd.env_remove("AGENTSTERM_HOME");
        }
        if let Some(ref bin) = self.extra_bin {
            if self.isolate_path {
                cmd.env("PATH", bin);
            } else {
                let cur_path = std::env::var("PATH").unwrap_or_default();
                cmd.env("PATH", format!("{}:{cur_path}", bin.display()));
            }
        }

        let mut child = cmd.spawn().expect("spawn daemon");
        let stdout = child.stdout.take().unwrap();
        let stderr = child.stderr.take().unwrap();
        let mut reader = BufReader::new(stdout);
        let mut line = String::new();
        reader.read_line(&mut line).unwrap();
        assert!(
            line.contains("listening on http://127.0.0.1"),
            "Unexpected startup line: {line}"
        );
        if self.assert_timestamp {
            // ISO-8601 UTC timestamp prefix (#61)
            assert!(
                line.contains('T') && line.contains("Z [INFO]"),
                "Missing timestamp: {line}"
            );
        }

        let state_root = self
            .app_home
            .clone()
            .unwrap_or_else(|| self.home.join(".agents-term"));
        let cfg: Value =
            serde_json::from_str(&fs::read_to_string(state_root.join("config.json")).unwrap())
                .unwrap();
        let token = cfg["token"].as_str().unwrap().to_string();

        // Drain stdout and stderr in the background so pipes never block the daemon.
        thread::spawn(move || {
            let mut sink = Vec::new();
            let _ = reader.read_to_end(&mut sink);
        });
        thread::spawn(move || {
            let mut err_reader = stderr;
            let mut sink = Vec::new();
            let _ = err_reader.read_to_end(&mut sink);
        });

        TestDaemon {
            child,
            port,
            token,
            home: self.home,
            remove_home_on_drop: self.remove_home_on_drop,
        }
    }
}

pub struct TestDaemon {
    pub child: Child,
    pub port: u16,
    pub token: String,
    pub home: PathBuf,
    remove_home_on_drop: bool,
}

impl TestDaemon {
    pub fn start(home: &Path, extra_bin: Option<&Path>) -> Self {
        Self::start_with_app_home(home, None, extra_bin)
    }

    pub fn start_with_app_home(
        home: &Path,
        app_home_override: Option<&Path>,
        extra_bin: Option<&Path>,
    ) -> Self {
        DaemonBuilder::new(home)
            .app_home_opt(app_home_override)
            .extra_bin_opt(extra_bin)
            .start()
    }

    pub fn start_with_isolated_path(home: &Path, isolated_bin: &Path) -> Self {
        DaemonBuilder::new(home)
            .extra_bin(isolated_bin)
            .isolate_path(true)
            .start()
    }

    /// Starts a daemon with exactly `extra_args` after the usual `serve` arguments (without
    /// automatically injecting `trace_args()`).
    pub fn spawn(
        home: &Path,
        app_home_override: Option<&Path>,
        extra_bin: Option<&Path>,
        extra_args: &[&str],
    ) -> Self {
        DaemonBuilder::new(home)
            .app_home_opt(app_home_override)
            .extra_bin_opt(extra_bin)
            .with_trace_args(false)
            .extra_args(extra_args.iter().copied())
            .start()
    }

    /// Starts an isolated scratch daemon in a fresh temp directory that is cleaned up on drop.
    pub fn start_scratch(prefix: &str) -> Self {
        let home = super::make_temp_dir(prefix).into_path();
        let app_home = home.join(".agents-term");
        DaemonBuilder::new(&home)
            .app_home(app_home)
            .remove_home_on_drop(true)
            .start()
    }

    pub fn pid(&self) -> u32 {
        self.child.id()
    }

    pub fn api(&self, method: &str, path: &str, body: Option<Value>) -> (u16, Value) {
        http::json_request(self.port, method, path, Some(&self.token), body)
    }

    /// Sends a raw request body and returns the raw response body, for image up/downloads.
    pub fn api_raw(
        &self,
        method: &str,
        path: &str,
        token: Option<&str>,
        body: Option<&[u8]>,
    ) -> (u16, String, Vec<u8>) {
        http::raw_bytes_request(self.port, method, path, token, body)
    }

    pub fn raw_request(
        &self,
        method: &str,
        path: &str,
        headers: &[(&str, &str)],
        body: &[u8],
    ) -> (u16, String) {
        http::raw_request_with_headers(self.port, method, path, headers, body)
    }

    pub fn json_api(&self, method: &str, path: &str, body: Option<Value>) -> (u16, Value) {
        let auth = format!("Bearer {}", self.token);
        let payload = body.map(|b| b.to_string()).unwrap_or_default();
        let mut hdrs = vec![("Authorization", auth.as_str())];
        if !payload.is_empty() {
            hdrs.push(("Content-Type", "application/json"));
        }
        let (status, body_str) = self.raw_request(method, path, &hdrs, payload.as_bytes());
        let parsed = serde_json::from_str(&body_str).unwrap_or_else(|_| json!({ "raw": body_str }));
        (status, parsed)
    }

    pub fn upload_image(&self, tab_id: &str, bytes: &[u8]) -> (u16, Value) {
        let (status, _, body) = self.api_raw(
            "POST",
            &format!("/api/tabs/{tab_id}/attachments"),
            Some(&self.token),
            Some(bytes),
        );
        (status, serde_json::from_slice(&body).unwrap_or(Value::Null))
    }

    pub fn create_tab(&self, agent: &str, cwd: &Path) -> String {
        let (st, created) = self.api(
            "POST",
            "/api/tabs",
            Some(json!({ "agent": agent, "cwd": cwd.to_string_lossy() })),
        );
        assert_eq!(st, 200, "{created}");
        created["tab"]["id"].as_str().unwrap().to_string()
    }

    pub fn wait_settled(&self, tab_id: &str, expected_msg_count: usize) -> Value {
        let deadline = Instant::now() + Duration::from_secs(10);
        loop {
            let (_, resp) = self.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
            let count = resp["messages"].as_array().map(Vec::len).unwrap_or(0);
            let status = resp["tab"]["status"].as_str().unwrap_or("").to_string();
            if count >= expected_msg_count && status != "working" {
                return resp;
            }
            assert!(
                Instant::now() < deadline,
                "Tab did not settle: status={status} msgs={count}"
            );
            thread::sleep(Duration::from_millis(50));
        }
    }

    pub fn kill_sigkill(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

impl Drop for TestDaemon {
    fn drop(&mut self) {
        unsafe {
            let _ = libc::kill(self.child.id() as libc::pid_t, libc::SIGTERM);
        }
        let deadline = Instant::now() + Duration::from_secs(3);
        let mut exited = false;
        while Instant::now() < deadline {
            if let Ok(Some(_)) = self.child.try_wait() {
                exited = true;
                break;
            }
            thread::sleep(Duration::from_millis(25));
        }
        if !exited {
            let _ = self.child.kill();
            let _ = self.child.wait();
        }
        if self.remove_home_on_drop {
            let _ = fs::remove_dir_all(&self.home);
        }
    }
}
