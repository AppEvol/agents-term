# Virtual Desktop

The virtual desktop lets you watch an agent use a browser or another GUI program on the VM, live in the app, while you keep steering it through chat. The phone is a spectator: the agent drives the desktop, and the app shows the picture. Tracking issue: [#453](https://github.com/AppEvol/agents-term/issues/453).

## What You See

- **Pane above the chat.** While a desktop runs, every agent tab shows a **Desktop** bar above its chat with the live picture under it. Tap the bar to fold the picture away, and tap the picture or the expand button for the full-screen view. The picture also hides while the keyboard is up.
- **Full-screen view.** Pinch to zoom, drag to move, double-tap to zoom in and out. Rotate the phone for a larger picture. **Stop** ends the desktop after a confirmation.
- **Menu entry.** **Desktop** in the overflow menu opens the full-screen view at any time. When no desktop runs, it offers **Start desktop**, or says what the VM is missing.

The stream is open only while the picture is on screen and the app is in the foreground. A folded pane, a backgrounded app and an idle screen all cost no traffic.

## VM Setup

The desktop needs TigerVNC's `Xvnc` on the VM. The daemon stays a static binary and starts it as an external program.

| Distro | Package |
|--------|---------|
| Debian, Ubuntu | `sudo apt install tigervnc-standalone-server` |
| Fedora, RHEL | `sudo dnf install tigervnc-server-minimal` |
| Alpine | `sudo apk add tigervnc` |
| Arch | `sudo pacman -S tigervnc` |

A browser is optional. If `google-chrome`, `google-chrome-stable`, `chromium` or `chromium-browser` is on the daemon's `PATH`, the desktop starts it. Without one the desktop still starts, and its status says that it has no browser. No window manager is needed: the browser window is sized to the screen.

## How Agents Use It

```sh
agentsterm-daemon desktop start     # also: stop, status; --size 1600x900 on start
```

The command prints the desktop's status as JSON, and agents are told about it in the default system prompt:

- `browserDebugUrl` is the DevTools endpoint of the desktop's browser. Browser tools (a Chrome DevTools or Playwright MCP server, for example) should attach to it instead of launching a browser of their own, which would not be on the desktop.
- `display` and `xauthority` are the values for `DISPLAY` and `XAUTHORITY`. Any GUI program started with them opens on the desktop.

Starting a running desktop changes nothing, except that it reopens the browser if the browser was closed.

## Architecture

```text
Android app ── WS /api/desktop/stream ──▶ agentsterm-daemon ── RFB, Unix socket ──▶ Xvnc ◀── X11 ── Chrome, GUI apps
            ◀── JPEG tiles ──────────────                   ◀── raw pixels ────────                        ▲
                                                                                    agents ── DevTools ────┘
```

### Display and browser (`daemon/src/desktop/`)

- `Xvnc` is started with a display number it picks itself (`-displayfd`), an X authority cookie the daemon generates for each start, and a Unix socket for viewers. It does not listen on TCP at all.
- The browser gets its own profile in `~/.agents-term/desktop/chrome-profile/`, so sign-ins survive restarts and never touch your everyday profile. It runs with `--remote-debugging-port` on localhost (9222 when free) and `--password-store=basic`.
- A supervisor task owns both processes. If the display dies, the desktop is reported as stopped with the reason. If the browser is closed, the status says so and the next `start` reopens it.
- The desktop stops with the daemon. If a daemon was killed and could not stop it, the next start first removes the leftover display and browser, found by their command lines. Otherwise the old browser would take over the new launch of the same profile.

### Stream (`daemon/src/desktop/rfb.rs`, `frame.rs`, `daemon/src/server/desktop_ws.rs`)

Each viewer gets its own connection from the daemon to `Xvnc`, speaking the small part of RFB the daemon needs: raw pixels in one pixel format. `Xvnc` tracks what each connection has not seen, so viewers cannot hold each other back and the daemon keeps no shared frame state.

Every binary message to the app is one **tile**: a 14-byte header followed by a JPEG image of one rectangle of the screen. All fields are big-endian.

| Offset | Size | Field |
|--------|------|-------|
| 0 | 1 | Message kind, always `1` |
| 1 | 1 | Flags: bit 0 is set on the last tile of an update |
| 2 | 2 | Screen width |
| 4 | 2 | Screen height |
| 6 | 2 | Tile x |
| 8 | 2 | Tile y |
| 10 | 2 | Tile width |
| 12 | 2 | Tile height |

- The first update is the whole screen. Later updates carry only what changed, merged into at most six tiles.
- The app answers the last tile of each update with a one-byte binary message, `1`. The daemon reads the next update from the display only after that. A slow connection therefore gets fewer, larger updates instead of a growing backlog, and an idle screen sends nothing.
- When the desktop stops, the daemon closes the stream. `GET /api/desktop/stream` answers `409` when no desktop runs.
- The layout is pinned for both sides by `contracts/wire-v1/desktop_stream.json`.

### Status

`DesktopStatus` (`state`: `unavailable`, `stopped`, `starting` or `running`; `detail`, `width`, `height`, `display`, `xauthority`, `browserDebugUrl`) is part of the workspace socket's `snapshot` and is broadcast as `desktop_status` on every change. The app follows those events only, so it shows the same state whether the user, an agent or another device changed it.

### App (`android/app/.../desktop/`, `.../ui/desktop/`)

- `DesktopStreamSession` owns the socket. It decodes tiles off the main thread, draws each finished update into one bitmap, and then acknowledges it. It connects only while a desktop runs, something watches it and the app is in the foreground, and it reconnects with backoff.
- `DesktopPane` and `DesktopViewerDialog` draw that bitmap in the draw phase, so a new picture never recomposes the chat around it.

## Security and Privacy

- **The picture travels only on the connection you already trust.** The stream is one more authenticated route of the daemon: same bearer token, same Tailscale address, no extra port.
- **Other users of the VM cannot see or use the desktop.** The viewer socket and the X authority cookie are readable by your user only, and `Xvnc` has no TCP listener.
- **Programs running as your user can.** Agents run as you, so they can read the cookie and reach the DevTools port, which has no password. That is the point of the feature, and it is the same trust agents already have over your files and credentials.
- **Saved passwords.** A VM has no desktop keyring, and Chrome waits for one before any network request unless told otherwise. With `--password-store=basic`, saved passwords are protected by the profile directory's permissions (`0700`) and nothing else. Chrome autofill works.
- **Prompt injection.** An agent with a signed-in browser can be steered by a hostile page. Watch what it does, keep the desktop's profile for accounts you would let an agent use, and stop the desktop when it is not needed.
- **Nothing is recorded.** Pixels are not written to logs, debug dumps or traces on either side.
- As root (a container, usually), Chrome is started with `--no-sandbox`, because it refuses to run its sandbox as root.

## Limits

- The app only watches. Tapping and typing on the desktop from the phone is not there yet; the stream's connection to `Xvnc` is where it would go.
- One desktop per VM, shared by all tabs.
- The desktop runs until it is stopped, and it stops with the daemon, so a daemon update or restart closes the browser. Its profile, and with it the sign-ins, stays.
- A desktop started with one size keeps it until it is stopped.
- Snap-packaged Chromium cannot use a profile under a hidden directory, so it does not work as the desktop's browser.

## Testing

| Layer | What it covers |
|-------|----------------|
| `daemon/src/desktop/` unit and property tests | RFB handshake and updates against scripted servers, arbitrary server bytes, tile merging, the tile header, leftover matching, the CLI |
| `daemon/tests/daemon_integration/desktop.rs` | Start, stream, acknowledged updates, two viewers, stop, start failure, cleanup after a killed daemon, with stand-ins for `Xvnc` and Chrome that speak the real protocols |
| `e2e/docker-vm/test_desktop_e2e.py` | The real `Xvnc` of Ubuntu 24.04, Debian 12, Fedora 41 and Alpine 3.21: flags, no TCP listener, stream, stop. The other images check the "not installed" answer |
| `DesktopStreamSessionTest`, `DesktopTileTest` | The app's session against a real WebSocket server with real JPEG decoding; the header parser |
| `DesktopUiTest`, `ChromeGoldenTest` (`desktop_pane`, `desktop_viewer`) | Pane and viewer behaviour, and their look in every theme |
| `ChatRouteCacheSurvivalUiTest`, `MainViewModelTest` | The desktop through the whole app |

## Acknowledgement

JPEG encoding uses the `jpeg-encoder` crate. This software is based in part on the work of the Independent JPEG Group.

## Related Docs

- [Daemon API Contract](daemon-api.md) — the `/api/desktop` routes
- [AgentsTerm Architecture](architecture.md) — where the desktop's files live
