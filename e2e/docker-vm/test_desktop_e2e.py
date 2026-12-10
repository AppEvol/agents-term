#!/usr/bin/env python3
"""Docker VM E2E tests for the virtual desktop against each distro's real TigerVNC."""

from __future__ import annotations

import json
import re
import socket
import struct
import time

import vm_harness


class DesktopDockerVmE2ETest(vm_harness.BaseDockerVmTest):
    """The daemon's display server flags and stream against the `Xvnc` a distro ships.

    The images have no browser, so the desktop comes up as an empty screen. That is enough to
    prove what differs between distros: finding the binary, the flags it accepts and the
    protocol it speaks.
    """

    def open_stream(self) -> vm_harness.MinimalWsClient:
        return vm_harness.MinimalWsClient("127.0.0.1", self.daemon_port, "/api/desktop/stream", token=self.token)

    def test_13_desktop_with_the_distros_own_xvnc(self) -> None:
        self.ensure_bootstrapped()
        if self.profile().has_xvnc:
            self.check_desktop_starts_streams_and_stops()
        else:
            self.check_desktop_says_what_is_missing()

    def check_desktop_says_what_is_missing(self) -> None:
        st, status = self.api("GET", "/api/desktop")
        self.assertEqual((st, status["state"]), (200, "unavailable"))
        self.assertIn("TigerVNC", status["detail"])
        st, err = self.api("POST", "/api/desktop/start")
        self.assertEqual((st, err["code"]), (409, "desktop_unavailable"))
        with self.assertRaises(ConnectionError):
            self.open_stream()

    def check_input_reaches_the_display(self, stream: vm_harness.MinimalWsClient, running: dict) -> None:
        """A viewer's tap and keys arrive at the real display as the events an X client sees.

        `xev` on the root window stands in for the browser. That the display server accepts a
        keysym it has no key for yet (the euro sign) differs between TigerVNC versions.
        """
        env = f"DISPLAY={running['display']} XAUTHORITY={running['xauthority']}"
        started = self.docker_exec(f"{env} nohup xev -root > /tmp/xev.log 2>&1 &")
        self.assertEqual(started.returncode, 0, started.stderr)
        expected = [
            r"ButtonPress event.*?\(200,150\).*?button 1,",
            r"ButtonRelease event.*?\(200,150\).*?button 1,",
            r"KeyPress event.*?\(keysym 0x61, a\)",
            r"KeyRelease event.*?\(keysym 0x61, a\)",
            r"KeyPress event.*?\(keysym 0x10020ac, U20AC\)",
        ]
        log = ""
        # `xev` needs a moment to start listening, so the input is repeated until it is seen.
        for _ in range(40):
            stream.send_binary(struct.pack(">BBHH", 2, 1, 200, 150))
            stream.send_binary(struct.pack(">BBHH", 2, 0, 200, 150))
            for keysym in (0x61, 0x010020AC):
                stream.send_binary(struct.pack(">BBI", 3, 1, keysym))
                stream.send_binary(struct.pack(">BBI", 3, 0, keysym))
            time.sleep(0.25)
            log = self.docker_exec("cat /tmp/xev.log").stdout
            if all(re.search(pattern, log, re.DOTALL) for pattern in expected):
                return
        self.fail(f"the display did not get the viewer's input; xev saw:\n{log[-2000:]}")

    def check_desktop_starts_streams_and_stops(self) -> None:
        st, status = self.api("GET", "/api/desktop")
        self.assertEqual((st, status["state"]), (200, "stopped"), status)
        st, running = self.api("POST", "/api/desktop/start", {"width": 1024, "height": 600})
        self.assertEqual((st, running.get("state")), (200, "running"), running)
        self.assertEqual((running["width"], running["height"]), (1024, 600))
        self.assertRegex(running["display"], r"^:\d+$")
        # No browser is installed, and the status says so instead of failing the start.
        self.assertIsNone(running["browserDebugUrl"])
        self.assertIn("without a browser", running["detail"])

        # Agents learn the display from the CLI on the VM.
        cli = self.docker_exec("~/.agents-term/bin/agentsterm-daemon desktop status")
        self.assertEqual(cli.returncode, 0, cli.stderr)
        self.assertEqual(json.loads(cli.stdout), running)
        self.assertIn(f"DISPLAY={running['display']}", cli.stderr)

        # Viewers reach the screen through the daemon only: Xvnc must not listen on TCP, where
        # it would serve the screen without a password. 5900 + display is where it would be.
        vnc_port = 5900 + int(running["display"][1:])
        probe = self.docker_exec(f"socat -u /dev/null TCP:127.0.0.1:{vnc_port},connect-timeout=2")
        self.assertNotEqual(probe.returncode, 0, "Xvnc accepts TCP connections")
        listing = self.docker_exec("ls -l ~/.agents-term/desktop/rfb.sock ~/.agents-term/desktop/Xauthority")
        self.assertEqual(listing.returncode, 0, listing.stderr)
        for line in listing.stdout.strip().splitlines():
            self.assertRegex(line, r"^.rw-------", "only the owner may reach the screen")

        stream = self.open_stream()
        self.addCleanup(stream.close)
        tile = stream.recv_binary()
        assert tile is not None
        kind, flags, screen_w, screen_h, x, y, w, h = struct.unpack(">BBHHHHHH", tile[:14])
        self.assertEqual((kind, flags & 1), (1, 1))
        self.assertEqual((screen_w, screen_h), (1024, 600))
        self.assertEqual((x, y, w, h), (0, 0, 1024, 600), "the first update is the whole screen")
        self.assertEqual(tile[14:16], b"\xff\xd8", "the image must be a JPEG")
        self.assertEqual(tile[-2:], b"\xff\xd9")

        # Nothing moves on an empty screen, so an acknowledged viewer costs no traffic.
        stream.send_binary(b"\x01")
        with self.assertRaises(socket.timeout):
            stream.recv_binary(timeout=1.5)

        self.check_input_reaches_the_display(stream, running)

        st, stopped = self.api("POST", "/api/desktop/stop")
        self.assertEqual((st, stopped["state"]), (200, "stopped"))
        self.assertIsNone(stream.recv_binary(timeout=10), "the stream must end with the desktop")
        gone = self.docker_exec("ls ~/.agents-term/desktop/rfb.sock; pgrep -x Xvnc || pgrep -x Xtigervnc")
        self.assertNotEqual(gone.returncode, 0, f"the display server is still there: {gone.stdout}")

        # A stopped desktop starts again, on a display that is free again.
        st, again = self.api("POST", "/api/desktop/start")
        self.assertEqual((st, again.get("state")), (200, "running"), again)
        self.assertEqual((again["width"], again["height"]), (1280, 720))
        st, _ = self.api("POST", "/api/desktop/stop")
        self.assertEqual(st, 200)
