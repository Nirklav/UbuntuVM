"""Boot Ubuntu and validate its private desktop transport using Linux-host QEMU."""

import argparse
from contextlib import ExitStack
import gzip
import json
from pathlib import Path
import secrets
import socket
import struct
import subprocess
import sys
import tempfile
import time


VIRTIO_GPU_SIZE = (2560, 1440)


def wait_for(path, marker, qemu, seconds):
    deadline = time.monotonic() + seconds
    while qemu.poll() is None and time.monotonic() < deadline:
        if marker in path.read_bytes():
            return
        time.sleep(0.5)
    raise RuntimeError(f"Missing guest marker {marker!r}")


def read_exact(stream, length):
    data = stream.read(length)
    if len(data) != length:
        raise EOFError("The guest closed the RFB connection")
    return data


def connect_rfb(stack, path):
    sock = stack.enter_context(socket.socket(socket.AF_UNIX))
    sock.settimeout(30)
    sock.connect(str(path))
    stream = stack.enter_context(sock.makefile("rb"))
    return sock, stream, *rfb_handshake(sock, stream)


def rfb_handshake(sock, stream):
    greeting = read_exact(stream, 12)
    assert greeting == b"RFB 003.008\n", greeting
    sock.sendall(greeting)
    count = read_exact(stream, 1)[0]
    assert 1 in read_exact(stream, count)
    sock.sendall(b"\x01")
    assert read_exact(stream, 4) == bytes(4)
    sock.sendall(b"\x01")
    width, height = struct.unpack(">HH", read_exact(stream, 4))
    read_exact(stream, 16)
    name_length, = struct.unpack(">I", read_exact(stream, 4))
    return width, height, read_exact(stream, name_length)


def app_request(stack, root, token, command, timeout=40, payload=b""):
    sock = stack.enter_context(socket.socket(socket.AF_UNIX))
    sock.settimeout(timeout)
    sock.connect(str(root / "apps.sock"))
    sock.sendall(f"UVAP1 {token}\n{command}\n".encode() + payload)
    stream = stack.enter_context(sock.makefile("rb"))
    assert read_exact(stream, 1) == b"\x00", command
    return sock, stream


def verify_file_transfer(root, token):
    def string(value):
        data = value.encode("utf-8")
        return struct.pack("!H", len(data)) + data

    folder = "Downloads/Android"
    name = "Файл из Android.bin"
    contents = bytes(range(256)) * 300
    with ExitStack() as stack:
        sock, _ = app_request(stack, root, token, "FILE_PUT", payload=string("interrupted.bin"))
        sock.sendall(struct.pack("!I", 10) + b"partial")
    for data in (contents, b""):
        with ExitStack() as stack:
            sock, stream = app_request(stack, root, token, "FILE_PUT", payload=string(name))
            for offset in range(0, len(data), 65536):
                chunk = data[offset:offset + 65536]
                sock.sendall(struct.pack("!I", len(chunk)) + chunk)
            sock.sendall(bytes(4))
            assert read_exact(stream, 1) == b"\x00"
    with ExitStack() as stack:
        _, stream = app_request(stack, root, token, "FILES", payload=string(folder) + string(""))
        more, count = struct.unpack("!?H", read_exact(stream, 3))
        assert not more
        files = []
        for _ in range(count):
            is_directory, length = struct.unpack("!?H", read_exact(stream, 3))
            assert not is_directory
            files.append(read_exact(stream, length).decode("utf-8"))
    duplicate = "Файл из Android (1).bin"
    assert files == [duplicate, name], files
    for basename, data in ((name, contents), (duplicate, b"")):
        with ExitStack() as stack:
            _, stream = app_request(stack, root, token, "FILE_GET", payload=string(f"{folder}/{basename}"))
            received = bytearray()
            while length := struct.unpack("!I", read_exact(stream, 4))[0]:
                received.extend(read_exact(stream, length))
            assert received == data
    print("Guest file transfers preserved Unicode names, duplicates, empty files, and file contents.", flush=True)


def verify_display_profiles(root, token):
    def display_modes():
        with ExitStack() as stack:
            _, stream = app_request(stack, root, token, "DISPLAY")
            width, height, scale, count = struct.unpack("!4H", read_exact(stream, 8))
            modes = [struct.unpack("!3H", read_exact(stream, 6)) for _ in range(count)]
            return (width, height, scale), modes

    def apply(mode):
        with ExitStack() as stack:
            app_request(stack, root, token, "DISPLAY {} {} {}".format(*mode))
        assert display_modes()[0] == mode, mode

    def verify_scanout(expected):
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            with ExitStack() as stack:
                _, _, width, height, _ = connect_rfb(stack, root / "scanout.sock")
            if (width, height) == expected:
                return
            time.sleep(0.25)
        raise AssertionError(f"Expected scanout at {expected}, got {(width, height)}")

    original, modes = display_modes()
    resized = next(mode for mode in reversed(modes) if mode[:2] < original[:2] and mode[2] == original[2])
    scaled = next(mode for mode in modes if mode[:2] == original[:2] and mode[2] != original[2])
    try:
        apply(resized)
        verify_scanout(resized[:2])
        apply(scaled)
        verify_scanout(scaled[:2])
    finally:
        apply(original)
    verify_scanout(original[:2])
    print(f"Ubuntu reported {len(modes)} display modes. Applied {resized}, {scaled} and restored {original}.",
          flush=True)


def test_app_frames(sock, stream, size, incremental):
    sock.sendall(struct.pack("!BBHHHH", 3, incremental, 0, 0, *size))
    assert read_exact(stream, 1) == b"\0", "Expected an app frame"
    _, count = struct.unpack("!BH", read_exact(stream, 3))
    layout = None
    received_pixels = False
    for _ in range(count):
        x, y, w, h, encoding = struct.unpack("!HHHHi", read_exact(stream, 12))
        if encoding == -308:
            screens = read_exact(stream, 4)[0]
            assert screens == 1 and y == 0, (screens, x, y)
            screen, _, _, _, _, flags = struct.unpack("!IHHHHI", read_exact(stream, 16))
            layout = (x, (w, h), screen, flags)
        else:
            assert encoding == 0, encoding
            read_exact(stream, w * h * 4)
            received_pixels |= w > 0 and h > 0
    return layout, received_pixels


def verify_app_windows(root, token):
    with ExitStack() as stack:
        deadline = time.monotonic() + 15
        while True:
            try:
                _, catalog = app_request(stack, root, token, "LIST", timeout=3)
                break
            except (ConnectionError, EOFError, TimeoutError):
                if time.monotonic() >= deadline:
                    raise
                time.sleep(0.5)
        apps = {}
        count, = struct.unpack("!I", read_exact(catalog, 4))
        for _ in range(count):
            entry = []
            for _ in range(2):
                length, = struct.unpack("!H", read_exact(catalog, 2))
                entry.append(read_exact(catalog, length).decode())
            apps[entry[0]] = entry[1]

        qhd_size = (2560, 1440)
        windows = []
        icons = set()
        for app, size in (("org.gnome.Nautilus.desktop", qhd_size),
                          ("org.gnome.Terminal.desktop", (900, 700))):
            assert app in apps, apps
            with ExitStack() as icon_request:
                _, icon_stream = app_request(icon_request, root, token, f"ICON {app}", timeout=10)
                length, = struct.unpack("!I", read_exact(icon_stream, 4))
                assert 24 <= length <= 64 * 1024, length
                icon = read_exact(icon_stream, length)
                assert icon[:16] == b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR", app
                width, height = struct.unpack("!II", icon[16:24])
                assert 0 < width <= 96 and 0 < height <= 96, (app, width, height)
                assert icon not in icons, f"Duplicate icon for {app}"
                icons.add(icon)
                print(f"Received the Ubuntu shortcut icon for {apps[app]}.", flush=True)
            sock, stream = app_request(stack, root, token, f"OPEN {size[0]} {size[1]} {app}")
            w, h, _ = rfb_handshake(sock, stream)
            assert (w, h) == size, (w, h)
            pixel_format = bytes((0, 0, 0, 0, 32, 24, 0, 1, 0, 255, 0, 255, 0, 255, 16, 8, 0, 0, 0, 0))
            sock.sendall(pixel_format + struct.pack("!BBHii", 2, 0, 2, 0, -308))
            layout = None
            deadline = time.monotonic() + 30
            painted = False
            while time.monotonic() < deadline:
                # TigerVNC sends a screen layout in response to each full request.
                update, painted = test_app_frames(sock, stream, size, incremental=layout is not None)
                layout = update or layout
                if painted and layout:
                    break
                time.sleep(0.3)
            else:
                raise AssertionError(f"No application frame for {app}, layout={layout}, painted={painted}")
            windows.append((sock, stream, layout))
            print(f"Opened {apps[app]} at {w}x{h} and received its own RFB display.", flush=True)

        sock, stream, (_, _, screen, flags) = windows[1]
        sock.sendall(struct.pack("!BBHHBBIHHHHI", 251, 0, *qhd_size, 1, 0, screen, 0, 0, *qhd_size, flags))
        for _ in range(4):
            layout, _ = test_app_frames(sock, stream, qhd_size, incremental=True)
            if layout and layout[:2] == (1, qhd_size):
                break
        else:
            raise AssertionError("The guest app rejected its Android window size")

        # Alt+F4 reaches Openbox in the terminal's display and closes just that app.
        for keysym, pressed in ((0xffe9, 1), (0xffc1, 1), (0xffc1, 0), (0xffe9, 0)):
            sock.sendall(struct.pack("!BBHI", 4, pressed, 0, keysym))
        assert stream.read(1) == b"", "The terminal should close its application display"
        files_socket, files_stream, _ = windows[0]
        # TigerVNC spends each full request on a layout update while ExtendedDesktopSize is enabled.
        files_socket.sendall(struct.pack("!BBHi", 2, 0, 1, 0))
        for _ in range(4):
            _, painted = test_app_frames(files_socket, files_stream, qhd_size, incremental=False)
            if painted:
                break
        else:
            raise AssertionError("Nautilus did not send pixels after Terminal closed")
        print(f"Resized Terminal to {qhd_size[0]}x{qhd_size[1]} and closed it while Nautilus remained open.", flush=True)


def read_frame(stream, rgb, width, height):
    message = read_exact(stream, 1)[0]
    while message in (2, 3):
        if message == 3:
            length, = struct.unpack(">I", read_exact(stream, 7)[3:])
            read_exact(stream, length)
        message = read_exact(stream, 1)[0]
    assert message == 0, message
    _, rectangles = struct.unpack(">BH", read_exact(stream, 3))
    cursor = False
    for _ in range(rectangles):
        x, y, w, h, encoding = struct.unpack(">HHHHi", read_exact(stream, 12))
        if encoding == -239:
            read_exact(stream, w * h * 4)
            mask = read_exact(stream, ((w + 7) // 8) * h)
            if w and h:
                assert x < w and y < h
                cursor |= any(mask)
            continue
        assert encoding == 0 and x + w <= width and y + h <= height
        for offset in range(h):
            bgrx = read_exact(stream, w * 4)
            start = ((y + offset) * width + x) * 3
            end = start + w * 3
            rgb[start:end:3] = bgrx[2::4]
            rgb[start + 1:end:3] = bgrx[1::4]
            rgb[start + 2:end:3] = bgrx[0::4]
    return cursor


def verify_desktop(root, screenshot, legacy):
    with ExitStack() as stack:
        events, stream, width, height, name = connect_rfb(stack, root / "desktop.sock")
        if legacy:
            assert name != b"UbuntuVM-virtio-gpu-input", name
            display = events
        else:
            assert name == b"UbuntuVM-virtio-gpu-input", name
            display, stream, width, height, _ = connect_rfb(stack, root / "scanout.sock")
        expected_size = (1600, 900) if legacy else VIRTIO_GPU_SIZE
        assert (width, height) == expected_size, (width, height)
        pixel_format = bytes((0, 0, 0, 0, 32, 24, 0, 1, 0, 255, 0, 255,
                              0, 255, 16, 8, 0, 0, 0, 0))
        display.sendall(pixel_format + struct.pack(">BBHii", 2, 0, 2, 0, -239))

        full_request = struct.pack(">BBHHHH", 3, 0, 0, 0, width, height)
        rgb = bytearray(width * height * 3)
        frame_received = cursor_received = False
        x, y = width // 2, 12
        events.sendall(struct.pack(">BBHH", 5, 0, x, y))
        deadline = time.monotonic() + 70
        while time.monotonic() < deadline:
            display.sendall(full_request)
            cursor_received |= read_frame(stream, rgb, width, height)
            frame_received = frame_received or len(set(rgb)) > 8
            if frame_received and cursor_received:
                break
            time.sleep(0.5)
        if screenshot:
            screenshot.write_bytes(f"P6\n{width} {height}\n255\n".encode() + rgb)
        assert frame_received, "GNOME frame contains almost no color data"
        assert cursor_received, "The display did not send a separate cursor shape"
        print(f"Received a nonblank GNOME frame at {width}x{height} and a separate cursor.", flush=True)

        # The calendar covers this row below the notification banners.
        row = 220 * width * 3
        menu_area = slice(row + (x - 80) * 3, row + (x + 80) * 3)
        original = rgb[menu_area]
        started = time.monotonic()
        events.sendall(struct.pack(">BBHHBBHH", 5, 1, x, y, 5, 0, x, y))
        for _ in range(30):
            display.sendall(full_request)
            read_frame(stream, rgb, width, height)
            if rgb[menu_area] != original:
                elapsed_ms = (time.monotonic() - started) * 1000
                print(f"GNOME opened the calendar after {elapsed_ms:.0f} ms.", flush=True)
                break
            time.sleep(0.25)
        else:
            raise AssertionError("Desktop input did not update the displayed frame")

        events.sendall(struct.pack(">BBHIBBHI", 4, 1, 0, 0xff1b, 4, 0, 0, 0xff1b))
        for _ in range(30):
            display.sendall(full_request)
            read_frame(stream, rgb, width, height)
            if rgb[menu_area] == original:
                print("Escape closed the GNOME calendar.", flush=True)
                return
            time.sleep(0.25)
        raise AssertionError("The displayed frame did not reflect a key press")


def shut_down(path):
    with socket.socket(socket.AF_UNIX) as sock:
        sock.settimeout(5)
        sock.connect(str(path))
        with sock.makefile("rb") as stream:
            assert "QMP" in json.loads(stream.readline())
            for command in ("qmp_capabilities", "system_powerdown"):
                sock.sendall(json.dumps({"execute": command}).encode() + b"\n")
                while True:
                    message = json.loads(stream.readline())
                    assert "error" not in message, message
                    if "return" in message:
                        break


def main(artifacts, screenshot, legacy, app_windows, display_profiles, files=False):
    with tempfile.TemporaryDirectory(prefix="ubuntuvm_") as location:
        root = Path(location)
        disk = root / "system.img"
        with gzip.open(artifacts / "system.img.gz") as compressed, disk.open("wb") as writable:
            zeros = bytes(64 * 1024)
            for block in iter(lambda: compressed.read(len(zeros)), b""):
                if block == zeros[:len(block)]:
                    writable.seek(len(block), 1)
                else:
                    writable.write(block)
            writable.truncate()
        assert disk.stat().st_size == 4 * 1024**3
        log = root / "serial.log"
        boot_parameters = "root=/dev/vda rw rootwait console=ttyAMA0 systemd.journald.forward_to_console=1"
        if not legacy:
            boot_parameters += " ubuntuvm.display=virtio-gpu"
        token = secrets.token_hex(16)
        network = f"user,id=net,restrict=on,hostfwd=unix:{root / 'desktop.sock'}-:5900"
        if app_windows or display_profiles or files:
            boot_parameters += f" ubuntuvm.apps_token={token}"
            network += f",hostfwd=unix:{root / 'apps.sock'}-:5901"
        with log.open("wb") as output:
            qemu = subprocess.Popen([
                "qemu-system-aarch64", "-machine", "virt", "-accel", "tcg,thread=multi",
                "-cpu", "max", "-smp", "4", "-m", "2048", "-display", "none", "-nodefaults",
                "-device", f"virtio-gpu-pci,xres={VIRTIO_GPU_SIZE[0]},yres={VIRTIO_GPU_SIZE[1]}",
                "-vnc", "unix:scanout.sock",
                "-serial", "stdio", "-monitor", "none", "-qmp", "unix:qmp.sock,server=on,wait=off",
                "-kernel", str(artifacts / "kernel"), "-initrd", str(artifacts / "initrd"),
                "-append", boot_parameters,
                "-drive", "file=system.img,format=raw,if=none,id=system",
                "-device", "virtio-blk-pci,drive=system",
                "-netdev", network,
                "-device", "virtio-net-pci,netdev=net,romfile=",
            ], cwd=root, stdin=subprocess.DEVNULL, stdout=output, stderr=subprocess.STDOUT)
            try:
                wait_for(log, b"Ready!", qemu, 240)
                if display_profiles:
                    verify_display_profiles(root, token)
                if files:
                    verify_file_transfer(root, token)
                if app_windows:
                    verify_app_windows(root, token)
                else:
                    verify_desktop(root, screenshot, legacy)
                shut_down(root / "qmp.sock")
                assert qemu.wait(timeout=30) == 0
                print("Guest shut down cleanly through QMP.", flush=True)
            except Exception:
                print(log.read_text(errors="replace")[-12_000:], file=sys.stderr)
                raise
            finally:
                if qemu.poll() is None:
                    qemu.kill()
                    qemu.wait()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("artifacts", type=Path)
    parser.add_argument("screenshot", type=Path, nargs="?")
    parser.add_argument("--legacy", action="store_true", help="boot with the TigerVNC desktop")
    parser.add_argument("--app-windows", action="store_true", help="verify separate Ubuntu app displays")
    parser.add_argument("--display-profiles", action="store_true", help="verify GNOME resolution and scale changes")
    parser.add_argument("--files", action="store_true", help="verify file exchange through the guest broker")
    options = parser.parse_args()
    if options.legacy and (options.app_windows or options.display_profiles or options.files):
        parser.error("--app-windows, --display-profiles and --files require the virtio-gpu desktop image")
    main(options.artifacts.resolve(), options.screenshot, options.legacy, options.app_windows, options.display_profiles,
         options.files)
