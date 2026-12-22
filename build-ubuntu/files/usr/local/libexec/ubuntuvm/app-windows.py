#!/usr/bin/python3
import hmac
import os
from pathlib import Path
import re
import secrets
import select
import signal
import socket
import socketserver
import struct
import subprocess
import sys
import tempfile
import threading
import time

from gi.repository import Gio, GLib
from file_transfer import list_files, receive_file, send_file


ADDRESS = ("10.0.2.15", 5901)
MAX_APPS = 512
MAX_WINDOWS = 6
# Match UML_DISPLAY_WINDOW_COUNT in the Android graphics backend.
MAX_GPU_WINDOWS = 3
MAX_BUFFER = 256 * 1024
ICON_SIZE = 96
MAX_ICON_BYTES = 64 * 1024
DISPLAY_NUMBERS = set(range(31, 31 + MAX_WINDOWS))
ACTIVE_APPS = set()
GPU_STREAMS = set()
WINDOW_STREAM = Path("/usr/local/libexec/ubuntuvm/window-stream")
LOCK = threading.Lock()
ICON_LOCK = threading.Lock()
DISPLAY_LOCK = threading.Lock()
DISPLAY_CONFIG = "org.gnome.Mutter.DisplayConfig"
DISPLAY_CONFIG_PATH = "/org/gnome/Mutter/DisplayConfig"
DISPLAY_CALL_TIMEOUT_MS = 15_000
APP_ID = re.compile(r"[^\x00-\x20\x7f/]{1,255}\.desktop\Z")
FILE_REQUESTS = {b"FILES\n": list_files, b"FILE_GET\n": send_file, b"FILE_PUT\n": receive_file}
FILE_SLOTS = threading.BoundedSemaphore(2)


def installed_apps():
    apps = []
    for app in Gio.AppInfo.get_all():
        app_id = app.get_id()
        if not app_id or len(app_id.encode("utf-8")) > 255 or not APP_ID.fullmatch(app_id):
            continue
        # The separate X11 session launches through Exec with D-Bus activation disabled.
        if (isinstance(app, Gio.DesktopAppInfo) and app.should_show()
                and (app.get_string("Exec") or "").strip()):
            apps.append(app)
    apps.sort(key=lambda app: (app.get_display_name().casefold(), app.get_id()))
    return {app.get_id(): app for app in apps[:MAX_APPS]}


def application_icon(app_id):
    app = installed_apps().get(app_id)
    icon = app.get_icon() if app is not None else None
    if icon is None:
        return None
    # A private icon theme can resolve GIO icons before or without a desktop display.
    with ICON_LOCK:
        try:
            import gi
            gi.require_version("Gtk", "3.0")
            from gi.repository import Gtk

            theme = Gtk.IconTheme.new()
            theme.set_custom_theme("Yaru")
            info = theme.lookup_by_gicon(icon, ICON_SIZE, Gtk.IconLookupFlags.FORCE_SIZE)
            if info is not None:
                success, png = info.load_icon().save_to_bufferv("png", [], [])
                if success and len(png) <= MAX_ICON_BYTES:
                    return png
        except (ImportError, ValueError, GLib.Error):
            pass
    return None


def launch_app(app_id):
    if app_id == "firefox.desktop":
        # Share the default profile with desktop Firefox; the wrapper hands off
        # the profile cleanly if Firefox is already running on the desktop.
        os.environ["UBUNTUVM_FIREFOX_WINDOW"] = "1"
        os.execl("/usr/local/bin/firefox", "firefox", "--no-remote")
    app = Gio.DesktopAppInfo.new(app_id)
    if app is None:
        raise RuntimeError(f"Could not find {app_id}")
    # Invoke the desktop entry on this display even if the app exports a D-Bus service.
    entry = GLib.KeyFile()
    entry.load_from_file(app.get_filename(), GLib.KeyFileFlags.NONE)
    entry.set_boolean("Desktop Entry", "DBusActivatable", False)
    app = Gio.DesktopAppInfo.new_from_keyfile(entry)
    if app is None or not app.launch([], None):
        raise RuntimeError(f"Could not launch {app_id}")
    # Keep the private session bus alive for D-Bus-activated programs.
    while True:
        signal.pause()


def desktop_display(selection):
    address = f"unix:path=/run/user/{os.getuid()}/bus"
    flags = Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION
    bus = Gio.DBusConnection.new_for_address_sync(address, flags, None, None)
    try:
        return configure_display(bus, selection)
    finally:
        bus.close_sync(None)


def configure_display(bus, selection):
    def call(method, arguments=None):
        return bus.call_sync(DISPLAY_CONFIG, DISPLAY_CONFIG_PATH, DISPLAY_CONFIG, method,
                             arguments, None, Gio.DBusCallFlags.NO_AUTO_START, DISPLAY_CALL_TIMEOUT_MS, None)

    serial, monitors, logical_monitors, properties = call("GetCurrentState").unpack()
    if len(logical_monitors) != 1 or len(logical_monitors[0][5]) != 1:
        raise RuntimeError("UbuntuVM display profiles require one active guest monitor")
    x, y, scale, transform, primary, (active,), _ = logical_monitors[0]
    _, modes, monitor_properties = next(monitor for monitor in monitors if monitor[0] == active)
    choices = {}
    current = None
    for mode_id, width, height, rate, _, scales, mode_properties in modes:
        if max(width, height) > 4096 or width * height > 3840 * 2160:
            continue
        is_current = mode_properties.get("is-current", False)
        if is_current:
            current = width, height, round(scale * 100)
        priority = is_current, mode_properties.get("is-preferred", False), rate
        for supported_scale in scales:
            key = width, height, round(supported_scale * 100)
            if key not in choices or priority > choices[key][0]:
                choices[key] = priority, mode_id, supported_scale
    if current not in choices or len(choices) > 512:
        raise RuntimeError("Unsupported UbuntuVM desktop display modes")
    if selection is None:
        return struct.pack("!4H", *current, len(choices)) + b"".join(
            struct.pack("!3H", *mode) for mode in sorted(choices))
    if selection not in choices:
        raise ValueError("Unsupported UbuntuVM display resolution or scale")
    if selection != current:
        _, mode_id, scale = choices[selection]
        monitor_options = {}
        if "is-underscanning" in monitor_properties:
            monitor_options["enable_underscanning"] = GLib.Variant("b", monitor_properties["is-underscanning"])
        options = {}
        if properties.get("supports-changing-layout-mode", False) and "layout-mode" in properties:
            options["layout-mode"] = GLib.Variant("u", properties["layout-mode"])
        logical = [(x, y, scale, transform, primary, [(active[0], mode_id, monitor_options)])]
        # Android stores the profiles. Keep Mutter's on-disk configuration independent.
        call("ApplyMonitorsConfig", GLib.Variant("(uua(iiduba(ssa{sv}))a{sv})", (serial, 1, logical, options)))
    return b""


class AppWindow:
    def __init__(self, app_id, number, width, height, directory):
        self.app_id = app_id
        self.display = f":{number}"
        self.geometry = f"{width}x{height}"
        self.rfb = str(directory / "vnc")
        self.authority = str(directory / "auth")
        self.processes = []
        self.checked_windows = set()
        self.screen_size = None
        runtime = directory / "runtime"
        runtime.mkdir(mode=0o700)
        user_runtime = f"/run/user/{os.getuid()}"
        self.env = dict(os.environ, DISPLAY=self.display, XAUTHORITY=self.authority,
                        XDG_RUNTIME_DIR=str(runtime), XDG_CURRENT_DESKTOP="Openbox",
                        XDG_SESSION_DESKTOP="openbox", XDG_SESSION_TYPE="x11",
                        GDK_BACKEND="x11", QT_QPA_PLATFORM="xcb", GSK_RENDERER="cairo",
                        LIBGL_ALWAYS_SOFTWARE="1",
                        PIPEWIRE_RUNTIME_DIR=user_runtime,
                        PULSE_SERVER=f"unix:{user_runtime}/pulse/native")
        for name in ("DBUS_SESSION_BUS_ADDRESS", "WAYLAND_DISPLAY", "DESKTOP_STARTUP_ID"):
            self.env.pop(name, None)

    def start_process(self, *args):
        process = subprocess.Popen(args, env=self.env, stdin=subprocess.DEVNULL,
                                   start_new_session=True)
        self.processes.append(process)
        return process

    def run_x11(self, *command):
        try:
            return subprocess.run(command, env=self.env, capture_output=True,
                                  timeout=2, check=True).stdout
        except (OSError, subprocess.SubprocessError):
            return None

    def windows_visible(self):
        properties = self.run_x11("xprop", "-root", "_NET_CLIENT_LIST", "_NET_DESKTOP_GEOMETRY")
        if properties is None:
            return None
        clients = re.search(rb"^_NET_CLIENT_LIST\(WINDOW\): window id # *(.*)$", properties, re.MULTILINE)
        if clients is None:
            return None
        ids = clients[1].strip()
        if ids and not re.fullmatch(rb"0x[0-9a-f]+(?:, 0x[0-9a-f]+)*", ids):
            return None
        windows = set(ids.split(b", ")) if ids else set()
        size = re.search(rb"^_NET_DESKTOP_GEOMETRY\(CARDINAL\) = (\d+, \d+)$", properties, re.MULTILINE)
        # GTK apps can restore their own size during startup. Maximize the mapped
        # client and reapply the request if the Android window changes the X11 screen.
        if size is not None and size[1] != self.screen_size:
            self.checked_windows.clear()
            self.screen_size = size[1]
        self.checked_windows.intersection_update(windows)
        for xid in windows - self.checked_windows:
            if self.maximize_window(xid.decode("ascii")):
                self.checked_windows.add(xid)
        return bool(windows)

    def maximize_window(self, xid):
        kind = self.run_x11("xprop", "-id", xid, "_OB_APP_TYPE", "WM_TRANSIENT_FOR")
        if kind is None:
            return False
        if b'= "normal"' in kind and b"WM_TRANSIENT_FOR(WINDOW)" not in kind:
            return self.run_x11("wmctrl", "-ir", xid, "-b", "add,maximized_vert,maximized_horz") is not None
        return True

    def wait_until(self, client, process, condition, seconds, stage):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline and process.poll() is None:
            # The Android client sends no bytes while the window is being created.
            if select.select([client], [], [], 0.1)[0]:
                raise ConnectionError("Client left during startup")
            if condition():
                return
        raise RuntimeError(f"{self.app_id} did not start its {stage}")

    def open(self, client, rfb):
        subprocess.run(["xauth", "-q", "-f", self.authority, "add", self.display,
                        "MIT-MAGIC-COOKIE-1", secrets.token_hex(16)], check=True, timeout=2)
        server = self.start_process("Xtigervnc", self.display, "-auth", self.authority,
                                    "-geometry", self.geometry, "-depth", "24", "-nolisten", "tcp",
                                    "-rfbport", "-1", "-rfbunixpath", self.rfb, "-rfbunixmode", "0600",
                                    "-SecurityTypes", "None", "-AcceptSetDesktopSize",
                                    "-SendPrimary=0", "-SetPrimary=0")

        def connect_rfb():
            try:
                rfb.connect(self.rfb)
                return True
            except (FileNotFoundError, ConnectionRefusedError):
                return False

        self.wait_until(client, server, connect_rfb, 5, "X11 display")
        wm = self.start_process("openbox", "--config-file", "/etc/xdg/openbox/rc.xml", "--sm-disable")

        def manager_ready():
            state = self.run_x11("xprop", "-root", "_NET_SUPPORTING_WM_CHECK")
            return state is not None and b"# 0x" in state

        self.wait_until(client, wm, manager_ready, 5, "window manager")
        app = self.start_process("dbus-run-session", "--", sys.executable, __file__, "--launch", self.app_id)
        self.wait_until(client, app, self.windows_visible, 25, "application window")

    def relay(self, client, rfb):
        client.setblocking(False)
        rfb.setblocking(False)
        outgoing = {client: bytearray(), rfb: bytearray()}
        peer = {client: rfb, rfb: client}
        check_at = time.monotonic() + 1
        missing_since = None
        while True:
            now = time.monotonic()
            if now >= check_at:
                visible = self.windows_visible()
                now = time.monotonic()
                # Require two seconds of consecutive, confirmed empty samples.
                if visible is not False:
                    missing_since = None
                elif missing_since is None:
                    missing_since = now
                elif now - missing_since >= 2:
                    return
                check_at = now + 1
            readers = [source for source in peer if len(outgoing[peer[source]]) < MAX_BUFFER]
            writers = [target for target in peer if outgoing[target]]
            readable, writable, _ = select.select(readers, writers, [], max(0, check_at - now))
            for source in readable:
                target_buffer = outgoing[peer[source]]
                data = source.recv(min(64 * 1024, MAX_BUFFER - len(target_buffer)))
                if not data:
                    return
                target_buffer.extend(data)
            for target in writable:
                del outgoing[target][:target.send(outgoing[target])]

    def close(self):
        for process in reversed(self.processes):
            self.signal_group(process, signal.SIGTERM)
        # Allow apps like Firefox time to flush their profile before SIGKILL.
        deadline = time.monotonic() + 3.0
        while time.monotonic() < deadline:
            if all(process.poll() is not None for process in self.processes):
                break
            time.sleep(0.05)
        for process in reversed(self.processes):
            self.signal_group(process, signal.SIGKILL)
        for process in self.processes:
            process.wait()

    @staticmethod
    def signal_group(process, command):
        # poll() may already have reaped a failed startup process.
        if process.returncode is None:
            try:
                os.killpg(process.pid, command)
            except ProcessLookupError:
                pass


class Request(socketserver.BaseRequestHandler):
    def handle(self):
        client = self.request
        client.settimeout(5)
        try:
            with client.makefile("rb", buffering=0) as source:
                auth = source.readline(80)
                if not hmac.compare_digest(auth, self.server.auth):
                    return
                command = source.readline(512)
                if command in FILE_REQUESTS:
                    client.settimeout(60)
                    if FILE_SLOTS.acquire(blocking=False):
                        try:
                            with client.makefile("rb") as payload:
                                FILE_REQUESTS[command](client, payload)
                        finally:
                            FILE_SLOTS.release()
                    else:
                        client.sendall(b"\x01")
                    return
            if command == b"LIST\n":
                apps = installed_apps()
                client.sendall(b"\x00" + struct.pack("!I", len(apps)))
                for app_id, app in apps.items():
                    for value in (app_id, app.get_display_name()[:256]):
                        encoded = value.encode("utf-8")
                        client.sendall(struct.pack("!H", len(encoded)) + encoded)
            elif command.startswith(b"ICON ") and command.endswith(b"\n"):
                png = application_icon(command[5:-1].decode("utf-8"))
                client.sendall(b"\x00" + struct.pack("!I", len(png)) + png if png else b"\x01")
            elif command == b"DISPLAY\n" or command.startswith(b"DISPLAY ") and command.endswith(b"\n"):
                self.display_profile(command.split()[1:])
            elif command.startswith(b"OPEN ") and command.endswith(b"\n"):
                _, width, height, app_id = command[:-1].decode("utf-8").split(" ", 3)
                self.open_window(int(width), int(height), app_id)
            elif command.startswith(b"OPEN_GPU ") and command.endswith(b"\n"):
                _, width, height, app_id = command[:-1].decode("utf-8").split(" ", 3)
                self.open_gpu_window(int(width), int(height), app_id)
        except (OSError, ValueError, EOFError, RuntimeError, subprocess.SubprocessError) as error:
            print(f"Application window request: {error}", file=sys.stderr, flush=True)

    def display_profile(self, arguments):
        try:
            selection = None
            if arguments:
                width, height, scale = map(int, arguments)
                selection = width, height, scale
            with DISPLAY_LOCK:
                result = desktop_display(selection)
            self.request.sendall(b"\x00" + result)
        except (GLib.Error, ValueError, RuntimeError, StopIteration) as error:
            print(f"UbuntuVM display profile: {error}", file=sys.stderr, flush=True)
            self.request.sendall(b"\x01")

    def open_window(self, width, height, app_id):
        if not (320 <= width <= 2560 and 240 <= height <= 1600) or app_id not in installed_apps():
            self.request.sendall(b"\x01")
            return
        with LOCK:
            if not DISPLAY_NUMBERS or app_id in ACTIVE_APPS:
                self.request.sendall(b"\x02")
                return
            number = DISPLAY_NUMBERS.pop()
            ACTIVE_APPS.add(app_id)
        try:
            with tempfile.TemporaryDirectory(prefix="ubuntuvm-app-") as directory, socket.socket(socket.AF_UNIX) as rfb:
                window = AppWindow(app_id, number, width, height, Path(directory))
                try:
                    try:
                        window.open(self.request, rfb)
                    except (OSError, RuntimeError, subprocess.SubprocessError):
                        self.request.sendall(b"\x03")
                        raise
                    self.request.sendall(b"\x00")
                    window.relay(self.request, rfb)
                finally:
                    window.close()
        finally:
            with LOCK:
                DISPLAY_NUMBERS.add(number)
                ACTIVE_APPS.remove(app_id)

    def open_gpu_window(self, width, height, app_id):
        if (not WINDOW_STREAM.is_file() or not (320 <= width <= 2560 and 240 <= height <= 1600)
                or app_id not in installed_apps()):
            self.request.sendall(b"\x01")
            return
        with LOCK:
            if app_id in ACTIVE_APPS or len(GPU_STREAMS) >= MAX_GPU_WINDOWS:
                self.request.sendall(b"\x02")
                return
            stream_id = secrets.randbelow(0xFFFFFFFF) + 1
            while stream_id in GPU_STREAMS:
                stream_id = secrets.randbelow(0xFFFFFFFF) + 1
            GPU_STREAMS.add(stream_id)
            ACTIVE_APPS.add(app_id)
        try:
            with tempfile.TemporaryDirectory(prefix="ubuntuvm-gpu-app-") as runtime:
                self.run_gpu_window(width, height, app_id, runtime, f"{stream_id:08x}")
        finally:
            with LOCK:
                ACTIVE_APPS.remove(app_id)
                GPU_STREAMS.remove(stream_id)

    def run_gpu_window(self, width, height, app_id, runtime, stream_id):
        # GNOME opens its overview on a fresh desktop and grabs X11 input there.
        # Opening a standalone app should switch to the normal desktop first.
        desktop_bus = f"unix:path=/run/user/{os.getuid()}/bus"
        try:
            subprocess.run(["busctl", "--address=" + desktop_bus, "--auto-start=no", "--timeout=1s",
                            "set-property", "org.gnome.Shell", "/org/gnome/Shell", "org.gnome.Shell",
                            "OverviewActive", "b", "false"], timeout=2,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        except (OSError, subprocess.TimeoutExpired):
            pass
        # Keep D-Bus activation and desktop portal sockets in the app's session.
        env = dict(os.environ, DISPLAY=":0", XAUTHORITY="/run/ubuntuvm-display/Xauthority",
                   XDG_RUNTIME_DIR=runtime, XDG_SESSION_TYPE="x11", GDK_BACKEND="x11",
                   QT_QPA_PLATFORM="xcb", UBUNTUVM_WINDOW_ID=stream_id)
        client = self.request
        client.setblocking(True)
        app = subprocess.Popen(["dbus-run-session", "--", sys.executable, __file__, "--launch",
                                app_id], env=env, stdin=subprocess.DEVNULL, start_new_session=True)
        try:
            with self.server.gpu_input_lock.open("a") as input_lock:
                capture = subprocess.run([str(WINDOW_STREAM), str(client.fileno()), stream_id,
                                          str(width), str(height), str(input_lock.fileno())],
                                         env=env, pass_fds=(client.fileno(), input_lock.fileno()),
                                         check=False)
            if capture.returncode:
                print(f"GPU window stream for {app_id} exited with {capture.returncode}",
                      file=sys.stderr, flush=True)
        finally:
            AppWindow.signal_group(app, signal.SIGTERM)
            try:
                app.wait(timeout=3)
            except subprocess.TimeoutExpired:
                AppWindow.signal_group(app, signal.SIGKILL)
                app.wait()


class Broker(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True
    slots = threading.BoundedSemaphore(MAX_WINDOWS + MAX_GPU_WINDOWS + 3)

    def process_request(self, request, address):
        if self.slots.acquire(blocking=False):
            try:
                super().process_request(request, address)
            except BaseException:
                self.slots.release()
                raise
        else:
            self.shutdown_request(request)

    def process_request_thread(self, request, address):
        try:
            super().process_request_thread(request, address)
        finally:
            self.slots.release()


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "--launch":
        launch_app(sys.argv[2])
    else:
        token = re.search(r"(?:^| )ubuntuvm\.apps_token=([0-9a-f]{32})(?= |$)",
                          Path("/proc/cmdline").read_text().strip())
        if token:
            with tempfile.TemporaryDirectory(prefix="ubuntuvm-app-broker-") as runtime, Broker(ADDRESS, Request) as broker:
                broker.auth = f"UVAP1 {token[1]}\n".encode("ascii")
                broker.gpu_input_lock = Path(runtime) / "input.lock"
                broker.serve_forever()
