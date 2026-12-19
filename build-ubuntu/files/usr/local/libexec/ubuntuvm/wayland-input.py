#!/usr/bin/env python3
"""UbuntuVM Wayland RFB input and clipboard bridge.

Speaks RFB 3.8 ("UbuntuVM-virtio-gpu-input") on /run/ubuntuvm-display/rfb:
  - Pointer (absolute X/Y, buttons, wheel) via Linux /dev/uinput
  - Keyboard (X11 keysyms incl. Unicode) and clipboard via org.gnome.Mutter.RemoteDesktop
  - Current monitor pixel size via org.gnome.Mutter.DisplayConfig
"""

import fcntl
import os
import socket
import struct
import sys
import threading
import time
import zlib

import gi

gi.require_version("Gio", "2.0")
gi.require_version("GLib", "2.0")
from gi.repository import Gio, GLib

SOCK_PATH = "/run/ubuntuvm-display/rfb"
SERVER_NAME = b"UbuntuVM-virtio-gpu-input"

# RFB Extended Clipboard constants (matching RfbClipboard.java)
EXTENDED_CLIPBOARD = -1063131698  # 0xc0a1e5ce signed 32-bit
CLIP_TEXT = 1
CLIP_CAPS = 1 << 24
CLIP_REQUEST = 1 << 25
CLIP_PEEK = 1 << 26
CLIP_NOTIFY = 1 << 27
CLIP_PROVIDE = 1 << 28
CLIP_FORMATS = 0xFFFF
CLIP_FEATURES = CLIP_TEXT | CLIP_REQUEST | CLIP_PEEK | CLIP_NOTIFY | CLIP_PROVIDE
MAX_TEXT_BYTES = 250 * 1024
MAX_MESSAGE_BYTES = 1024 * 1024

# Linux input / uinput constants (64-bit ARM64)
EV_SYN = 0x00
EV_KEY = 0x01
EV_REL = 0x02
EV_ABS = 0x03
SYN_REPORT = 0x00
BTN_LEFT = 0x110
BTN_RIGHT = 0x111
BTN_MIDDLE = 0x112
REL_HWHEEL = 0x06
REL_WHEEL = 0x08
ABS_X = 0x00
ABS_Y = 0x01
ABS_MAX = 65535
BUS_VIRTUAL = 0x06

UI_DEV_CREATE = 0x5501
UI_DEV_DESTROY = 0x5502
UI_DEV_SETUP = 0x405C5503
UI_ABS_SETUP = 0x401C5504
UI_SET_EVBIT = 0x40045564
UI_SET_KEYBIT = 0x40045565
UI_SET_RELBIT = 0x40045566
UI_SET_ABSBIT = 0x40045567

INPUT_EVENT_FMT = "llHHi"
PREFERRED_MIMES = ("text/plain;charset=utf-8", "text/plain", "UTF8_STRING")


class UInputPointer:
    """Absolute pointer + mouse buttons + scroll wheel via /dev/uinput."""

    def __init__(self):
        self.fd = -1
        self.lock = threading.Lock()
        self._open()

    def _open(self):
        fd = os.open("/dev/uinput", os.O_WRONLY | os.O_NONBLOCK)
        try:
            fcntl.ioctl(fd, UI_SET_EVBIT, EV_KEY)
            fcntl.ioctl(fd, UI_SET_KEYBIT, BTN_LEFT)
            fcntl.ioctl(fd, UI_SET_KEYBIT, BTN_RIGHT)
            fcntl.ioctl(fd, UI_SET_KEYBIT, BTN_MIDDLE)

            fcntl.ioctl(fd, UI_SET_EVBIT, EV_REL)
            fcntl.ioctl(fd, UI_SET_RELBIT, REL_WHEEL)
            fcntl.ioctl(fd, UI_SET_RELBIT, REL_HWHEEL)

            fcntl.ioctl(fd, UI_SET_EVBIT, EV_ABS)
            fcntl.ioctl(fd, UI_SET_ABSBIT, ABS_X)
            fcntl.ioctl(fd, UI_SET_ABSBIT, ABS_Y)

            for code in (ABS_X, ABS_Y):
                # struct uinput_abs_setup: uint16 code, pad(2), struct input_absinfo (6 x int32)
                abs_setup = struct.pack("HHiiiiii", code, 0, 0, 0, ABS_MAX, 0, 0, 0)
                fcntl.ioctl(fd, UI_ABS_SETUP, abs_setup)

            # struct uinput_setup: struct input_id (4 x uint16), char name[80], uint32 ff_effects_max
            name = b"UbuntuVM Pointer".ljust(80, b"\x00")
            setup = struct.pack("HHHH80sI", BUS_VIRTUAL, 0x1AF4, 0x0001, 1, name, 0)
            fcntl.ioctl(fd, UI_DEV_SETUP, setup)
            fcntl.ioctl(fd, UI_DEV_CREATE)
            self.fd = fd
            print("uinput absolute pointer ready", flush=True)
        except Exception:
            os.close(fd)
            raise

    def close(self):
        with self.lock:
            if self.fd >= 0:
                try:
                    fcntl.ioctl(self.fd, UI_DEV_DESTROY)
                except OSError:
                    pass
                os.close(self.fd)
                self.fd = -1

    def emit(self, events):
        if not events:
            return
        buf = bytearray()
        for ev_type, code, value in events:
            buf.extend(struct.pack(INPUT_EVENT_FMT, 0, 0, ev_type, code, int(value)))
        buf.extend(struct.pack(INPUT_EVENT_FMT, 0, 0, EV_SYN, SYN_REPORT, 0))
        with self.lock:
            if self.fd >= 0:
                os.write(self.fd, buf)


class DisplaySizeTracker:
    """Tracks current physical pixel size from org.gnome.Mutter.DisplayConfig."""

    def __init__(self, bus):
        self.bus = bus
        self.lock = threading.Lock()
        self.width = 1920
        self.height = 1200
        self.proxy = Gio.DBusProxy.new_sync(
            bus, Gio.DBusProxyFlags.NONE, None,
            "org.gnome.Mutter.DisplayConfig",
            "/org/gnome/Mutter/DisplayConfig",
            "org.gnome.Mutter.DisplayConfig",
            None,
        )
        self.proxy.connect("g-signal", self._on_signal)
        self.refresh()

    def _on_signal(self, _proxy, _sender, signal_name, _params):
        if signal_name == "MonitorsChanged":
            self.refresh()

    def refresh(self):
        try:
            res = self.proxy.call_sync("GetCurrentState", None, Gio.DBusCallFlags.NO_AUTO_START, 3000, None)
            _serial, monitors, _logical, _props = res.unpack()
            for _spec, modes, _mprops in monitors:
                for _mode_id, w, h, _rate, _pref_scale, _scales, props in modes:
                    if props.get("is-current", False) and w > 0 and h > 0:
                        with self.lock:
                            self.width = int(w)
                            self.height = int(h)
                        print(f"Display size updated: {w}x{h}", flush=True)
                        return
        except Exception as e:
            print(f"DisplayConfig refresh warning: {e}", flush=True)

    def get(self):
        with self.lock:
            return self.width, self.height


class MutterBridge:
    """Handles keyboard keysyms and clipboard via org.gnome.Mutter.RemoteDesktop."""

    def __init__(self, server):
        self.server = server
        self.bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
        self.display_size = DisplaySizeTracker(self.bus)
        self.session = None
        self.lock = threading.Lock()
        self.guest_mime = None
        self.clipboard_enabled = False
        self.connect_session()

    def connect_session(self):
        rd = Gio.DBusProxy.new_sync(
            self.bus, Gio.DBusProxyFlags.NONE, None,
            "org.gnome.Mutter.RemoteDesktop",
            "/org/gnome/Mutter/RemoteDesktop",
            "org.gnome.Mutter.RemoteDesktop",
            None,
        )
        res = rd.call_sync("CreateSession", None, Gio.DBusCallFlags.NONE, 5000, None)
        path = res.unpack()[0]
        sess = Gio.DBusProxy.new_sync(
            self.bus, Gio.DBusProxyFlags.NONE, None,
            "org.gnome.Mutter.RemoteDesktop",
            path,
            "org.gnome.Mutter.RemoteDesktop.Session",
            None,
        )
        sess.connect("g-signal", self._on_signal)
        try:
            sess.call_sync(
                "EnableClipboard",
                GLib.Variant("(a{sv})", ({},)),
                Gio.DBusCallFlags.NO_AUTO_START,
                3000,
                None,
            )
            self.clipboard_enabled = True
        except Exception as e:
            print(f"EnableClipboard unavailable: {e}", flush=True)
            self.clipboard_enabled = False
        sess.call_sync("Start", None, Gio.DBusCallFlags.NO_AUTO_START, 5000, None)
        with self.lock:
            self.session = sess
        print(f"RemoteDesktop session started: {path} (clipboard={self.clipboard_enabled})", flush=True)

    def _on_signal(self, _proxy, _sender, signal_name, params):
        if signal_name == "Closed":
            print("RemoteDesktop session closed, reconnecting...", flush=True)
            with self.lock:
                self.session = None
            threading.Thread(target=self._reconnect, daemon=True).start()
        elif signal_name == "SelectionOwnerChanged":
            options = params.unpack()[0]
            if options.get("session-is-owner", False):
                return
            mimes = options.get("mime-types", [])
            chosen = next((m for m in PREFERRED_MIMES if m in mimes), None)
            self.guest_mime = chosen
            if chosen:
                self.server.notify_guest_clipboard()
        elif signal_name == "SelectionTransfer":
            mime, serial = params.unpack()
            threading.Thread(target=self._handle_transfer, args=(mime, serial), daemon=True).start()

    def _reconnect(self):
        for _ in range(30):
            try:
                self.connect_session()
                return
            except Exception as e:
                print(f"RemoteDesktop reconnect failed: {e}", flush=True)
                time.sleep(1.0)

    def keysym(self, sym, pressed):
        with self.lock:
            sess = self.session
        if not sess:
            return
        try:
            sess.call(
                "NotifyKeyboardKeysym",
                GLib.Variant("(ub)", (int(sym) & 0xFFFFFFFF, bool(pressed))),
                Gio.DBusCallFlags.NO_AUTO_START,
                1000,
                None,
                None,
                None,
            )
        except Exception as e:
            print(f"NotifyKeyboardKeysym err: {e}", flush=True)

    def set_selection(self):
        if not self.clipboard_enabled:
            return
        with self.lock:
            sess = self.session
        if not sess:
            return
        try:
            opts = {"mime-types": GLib.Variant("as", ["text/plain;charset=utf-8", "text/plain"])}
            sess.call(
                "SetSelection",
                GLib.Variant("(a{sv})", (opts,)),
                Gio.DBusCallFlags.NO_AUTO_START,
                2000,
                None,
                None,
                None,
            )
        except Exception as e:
            print(f"SetSelection err: {e}", flush=True)

    def read_guest_clipboard(self):
        if not self.clipboard_enabled or not self.guest_mime:
            return None
        with self.lock:
            sess = self.session
        if not sess:
            return None
        try:
            res, fd_list = sess.call_with_unix_fd_list_sync(
                "SelectionRead",
                GLib.Variant("(s)", (self.guest_mime,)),
                Gio.DBusCallFlags.NO_AUTO_START,
                3000,
                None,
                None,
            )
            fd_idx = res.unpack()[0]
            fd = fd_list.get(fd_idx)
            try:
                chunks = []
                total = 0
                while total < MAX_TEXT_BYTES:
                    data = os.read(fd, 65536)
                    if not data:
                        break
                    chunks.append(data)
                    total += len(data)
                return b"".join(chunks)
            finally:
                os.close(fd)
        except Exception as e:
            print(f"SelectionRead err: {e}", flush=True)
            return None

    def _handle_transfer(self, _mime, serial):
        with self.lock:
            sess = self.session
        if not sess:
            return
        text_bytes = self.server.fetch_android_clipboard(timeout=2.5)
        if text_bytes is None:
            try:
                sess.call_sync(
                    "SelectionWriteDone",
                    GLib.Variant("(ub)", (serial, False)),
                    Gio.DBusCallFlags.NO_AUTO_START,
                    2000,
                    None,
                )
            except Exception:
                pass
            return
        try:
            res, fd_list = sess.call_with_unix_fd_list_sync(
                "SelectionWrite",
                GLib.Variant("(u)", (serial,)),
                Gio.DBusCallFlags.NO_AUTO_START,
                2000,
                None,
                None,
            )
            fd_idx = res.unpack()[0]
            fd = fd_list.get(fd_idx)
            success = False
            try:
                view = memoryview(text_bytes)
                written = 0
                while written < len(view):
                    n = os.write(fd, view[written:])
                    if n <= 0:
                        break
                    written += n
                success = written == len(view)
            finally:
                os.close(fd)
            sess.call_sync(
                "SelectionWriteDone",
                GLib.Variant("(ub)", (serial, success)),
                Gio.DBusCallFlags.NO_AUTO_START,
                2000,
                None,
            )
        except Exception as e:
            print(f"SelectionWrite err: {e}", flush=True)
            try:
                sess.call_sync(
                    "SelectionWriteDone",
                    GLib.Variant("(ub)", (serial, False)),
                    Gio.DBusCallFlags.NO_AUTO_START,
                    2000,
                    None,
                )
            except Exception:
                pass


def recv_exact(conn, n):
    buf = bytearray()
    while len(buf) < n:
        chunk = conn.recv(n - len(buf))
        if not chunk:
            raise EOFError()
        buf.extend(chunk)
    return bytes(buf)


def encode_rfb_clipboard_text(utf8_bytes):
    text = utf8_bytes.replace(b"\r\n", b"\n").replace(b"\r", b"\n").replace(b"\n", b"\r\n")
    if len(text) >= MAX_TEXT_BYTES or b"\x00" in text:
        return None
    raw = struct.pack("!I", len(text) + 1) + text + b"\x00"
    return zlib.compress(raw)


def decode_rfb_clipboard_text(payload):
    if not payload:
        return None
    try:
        raw = zlib.decompress(payload)
        if len(raw) < 4:
            return None
        length = struct.unpack("!I", raw[:4])[0]
        if length <= 0 or length > MAX_TEXT_BYTES or len(raw) < 4 + length:
            return None
        data = raw[4 : 4 + length]
        if data[-1] != 0:
            return None
        return data[:-1].replace(b"\r\n", b"\n")
    except Exception:
        return None


class RfbClient:
    def __init__(self, conn, server):
        self.conn = conn
        self.server = server
        self.send_lock = threading.Lock()
        self.ext_clipboard = False
        self.last_mask = 0
        self.last_abs_x = -1
        self.last_abs_y = -1

    def send_cut_text(self, flags, payload=b""):
        length = -(4 + len(payload))
        msg = struct.pack("!BBHiI", 3, 0, 0, length, flags) + payload
        with self.send_lock:
            self.conn.sendall(msg)

    def run(self):
        try:
            self.conn.sendall(b"RFB 003.008\n")
            _ver = recv_exact(self.conn, 12)
            self.conn.sendall(b"\x01\x01")
            _sec = recv_exact(self.conn, 1)
            self.conn.sendall(b"\x00\x00\x00\x00")
            _init = recv_exact(self.conn, 1)
            w, h = self.server.bridge.display_size.get()
            pf = struct.pack("!BBBBHHHBBBxxx", 32, 24, 0, 1, 255, 255, 255, 16, 8, 0)
            msg = struct.pack("!HH", w, h) + pf + struct.pack("!I", len(SERVER_NAME)) + SERVER_NAME
            self.conn.sendall(msg)
            self.server.add_client(self)

            while True:
                t = recv_exact(self.conn, 1)[0]
                if t == 0:  # SetPixelFormat
                    recv_exact(self.conn, 19)
                elif t == 2:  # SetEncodings
                    _, count = struct.unpack("!BH", recv_exact(self.conn, 3))
                    encs = struct.unpack(f"!{count}i", recv_exact(self.conn, count * 4))
                    if EXTENDED_CLIPBOARD in encs and not self.ext_clipboard:
                        self.ext_clipboard = True
                        self.send_cut_text(CLIP_CAPS | CLIP_FEATURES, b"\x00\x00\x00\x00")
                elif t == 3:  # FramebufferUpdateRequest
                    recv_exact(self.conn, 9)
                elif t == 4:  # KeyEvent
                    down, _pad, sym = struct.unpack("!BHI", recv_exact(self.conn, 7))
                    self.server.bridge.keysym(sym, bool(down))
                elif t == 5:  # PointerEvent
                    mask, x, y = struct.unpack("!BHH", recv_exact(self.conn, 5))
                    self._handle_pointer(mask, x, y)
                elif t == 6:  # ClientCutText
                    _pad = recv_exact(self.conn, 3)
                    length = struct.unpack("!i", recv_exact(self.conn, 4))[0]
                    if length >= 0:
                        if length > 0:
                            recv_exact(self.conn, length)
                    else:
                        total = -length
                        if total < 4 or total > MAX_MESSAGE_BYTES:
                            if total > 0:
                                recv_exact(self.conn, total)
                            continue
                        flags = struct.unpack("!I", recv_exact(self.conn, 4))[0]
                        payload = recv_exact(self.conn, total - 4) if total > 4 else b""
                        self._handle_clipboard(flags, payload)
                else:
                    print(f"Unsupported RFB message type {t}", flush=True)
                    break
        except (EOFError, OSError):
            pass
        finally:
            self.server.remove_client(self)
            try:
                self.conn.close()
            except OSError:
                pass

    def _handle_pointer(self, mask, x, y):
        w, h = self.server.bridge.display_size.get()
        abs_x = max(0, min(ABS_MAX, int(round(x * ABS_MAX / max(1, w - 1)))))
        abs_y = max(0, min(ABS_MAX, int(round(y * ABS_MAX / max(1, h - 1)))))
        events = []
        if abs_x != self.last_abs_x:
            events.append((EV_ABS, ABS_X, abs_x))
            self.last_abs_x = abs_x
        if abs_y != self.last_abs_y:
            events.append((EV_ABS, ABS_Y, abs_y))
            self.last_abs_y = abs_y

        diff = mask ^ self.last_mask
        if diff & 1:
            events.append((EV_KEY, BTN_LEFT, 1 if (mask & 1) else 0))
        if diff & 2:
            events.append((EV_KEY, BTN_MIDDLE, 1 if (mask & 2) else 0))
        if diff & 4:
            events.append((EV_KEY, BTN_RIGHT, 1 if (mask & 4) else 0))
        if (mask & 8) and not (self.last_mask & 8):
            events.append((EV_REL, REL_WHEEL, 1))
        if (mask & 16) and not (self.last_mask & 16):
            events.append((EV_REL, REL_WHEEL, -1))
        if (mask & 32) and not (self.last_mask & 32):
            events.append((EV_REL, REL_HWHEEL, -1))
        if (mask & 64) and not (self.last_mask & 64):
            events.append((EV_REL, REL_HWHEEL, 1))
        self.last_mask = mask

        if events:
            self.server.pointer.emit(events)

    def _handle_clipboard(self, flags, payload):
        if flags & CLIP_CAPS:
            return
        action = flags & ~CLIP_FORMATS
        if action == CLIP_NOTIFY:
            if flags & CLIP_TEXT:
                self.server.on_android_clipboard_notify(self)
        elif action == CLIP_REQUEST:
            if flags & CLIP_TEXT:
                threading.Thread(target=self._provide_guest_clipboard, daemon=True).start()
        elif action == CLIP_PEEK:
            has_text = bool(self.server.bridge.guest_mime)
            try:
                self.send_cut_text(CLIP_NOTIFY | (CLIP_TEXT if has_text else 0))
            except OSError:
                pass
        elif action == CLIP_PROVIDE:
            if flags & CLIP_TEXT:
                data = decode_rfb_clipboard_text(payload)
                self.server.on_android_clipboard_provide(data)

    def _provide_guest_clipboard(self):
        data = self.server.bridge.read_guest_clipboard()
        if not data:
            return
        compressed = encode_rfb_clipboard_text(data)
        if not compressed:
            return
        try:
            self.send_cut_text(CLIP_PROVIDE | CLIP_TEXT, compressed)
        except OSError:
            pass


class WaylandInputServer:
    def __init__(self):
        self.pointer = UInputPointer()
        self.clients = set()
        self.clients_lock = threading.Lock()
        self.android_owner = None
        self.pending_clip_event = threading.Event()
        self.pending_clip_data = None
        self.clip_lock = threading.Lock()
        self.bridge = None

    def add_client(self, client):
        with self.clients_lock:
            self.clients.add(client)

    def remove_client(self, client):
        with self.clients_lock:
            self.clients.discard(client)
        with self.clip_lock:
            if self.android_owner is client:
                self.android_owner = None

    def notify_guest_clipboard(self):
        with self.clients_lock:
            targets = [c for c in self.clients if c.ext_clipboard]
        for c in targets:
            try:
                c.send_cut_text(CLIP_NOTIFY | CLIP_TEXT)
            except OSError:
                pass

    def on_android_clipboard_notify(self, client):
        with self.clip_lock:
            self.android_owner = client
        self.bridge.set_selection()

    def on_android_clipboard_provide(self, data):
        with self.clip_lock:
            self.pending_clip_data = data
            self.pending_clip_event.set()

    def fetch_android_clipboard(self, timeout=2.5):
        with self.clip_lock:
            owner = self.android_owner
            if not owner:
                return None
            self.pending_clip_data = None
            self.pending_clip_event.clear()
        try:
            owner.send_cut_text(CLIP_REQUEST | CLIP_TEXT)
        except OSError:
            return None
        if not self.pending_clip_event.wait(timeout):
            return None
        with self.clip_lock:
            return self.pending_clip_data

    def run(self):
        for i in range(120):
            try:
                self.bridge = MutterBridge(self)
                break
            except Exception as e:
                if i % 10 == 0:
                    print(f"Waiting for Mutter RemoteDesktop ({i}): {e}", flush=True)
                time.sleep(0.5)
        if not self.bridge:
            print("Timed out waiting for Mutter RemoteDesktop", file=sys.stderr, flush=True)
            sys.exit(1)

        os.makedirs(os.path.dirname(SOCK_PATH), mode=0o700, exist_ok=True)
        try:
            os.unlink(SOCK_PATH)
        except FileNotFoundError:
            pass
        srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        srv.bind(SOCK_PATH)
        os.chmod(SOCK_PATH, 0o600)
        srv.listen(8)
        print(f"Wayland RFB input bridge listening on {SOCK_PATH}", flush=True)

        loop = GLib.MainLoop()
        threading.Thread(target=loop.run, daemon=True).start()

        try:
            while True:
                conn, _ = srv.accept()
                client = RfbClient(conn, self)
                threading.Thread(target=client.run, daemon=True).start()
        finally:
            self.pointer.close()


if __name__ == "__main__":
    WaylandInputServer().run()
