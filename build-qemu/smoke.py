"""Boot Ubuntu and validate its private desktop transport using Linux-host QEMU."""

import argparse
from contextlib import ExitStack
import gzip
import json
from pathlib import Path
import socket
import struct
import subprocess
import sys
import tempfile
import time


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
    sock.settimeout(15)
    sock.connect(str(path))
    stream = stack.enter_context(sock.makefile("rb"))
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
    return sock, stream, width, height, read_exact(stream, name_length)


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
        assert (width, height) == (1600, 900), (width, height)
        pixel_format = bytes((0, 0, 0, 0, 32, 24, 0, 1, 0, 255, 0, 255,
                              0, 255, 16, 8, 0, 0, 0, 0))
        display.sendall(pixel_format + struct.pack(">BBHii", 2, 0, 2, 0, -239))

        request = struct.pack(">BBHHHH", 3, 1, 0, 0, width, height)
        display.sendall(struct.pack(">BBHHHH", 3, 0, 0, 0, width, height))
        rgb = bytearray(width * height * 3)
        frame_received = cursor_received = False
        x, y = width // 4, height // 3
        for _ in range(8):
            cursor_received |= read_frame(stream, rgb, width, height)
            if not frame_received and len(set(rgb)) > 8:
                frame_received = True
                events.sendall(struct.pack(">BBHH", 5, 0, x, y))
            if frame_received and cursor_received:
                break
            display.sendall(request)
        assert frame_received, "Xfce frame contains almost no color data"
        assert cursor_received, "The display did not send a separate cursor shape"
        if screenshot:
            screenshot.write_bytes(f"P6\n{width} {height}\n255\n".encode() + rgb)
        print(f"Received a nonblank Xfce frame at {width}x{height} and a separate cursor.", flush=True)
        if legacy:
            return

        # Opening the desktop context menu should change pixels near the pointer.
        row = (y + 16) * width * 3
        menu_area = slice(row + (x + 12) * 3, row + (x + 100) * 3)
        original = rgb[menu_area]
        display.sendall(request)
        started = time.monotonic()
        events.sendall(struct.pack(">BBHHBBHH", 5, 4, x, y, 5, 0, x, y))
        for _ in range(8):
            read_frame(stream, rgb, width, height)
            if rgb[menu_area] != original:
                elapsed_ms = (time.monotonic() - started) * 1000
                print(f"Received a new Xfce frame {elapsed_ms:.0f} ms after a right-click.", flush=True)
                break
            display.sendall(request)
        else:
            raise AssertionError("Desktop input did not update the displayed frame")

        display.sendall(request)
        events.sendall(struct.pack(">BBHIBBHI", 4, 1, 0, 0xff1b, 4, 0, 0, 0xff1b))
        for _ in range(8):
            read_frame(stream, rgb, width, height)
            if rgb[menu_area] == original:
                print("Escape closed the Xfce context menu.", flush=True)
                return
            display.sendall(request)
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


def main(artifacts, screenshot, legacy):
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
        with log.open("wb") as output:
            qemu = subprocess.Popen([
                "qemu-system-aarch64", "-machine", "virt", "-accel", "tcg,thread=multi",
                "-cpu", "max", "-smp", "2", "-m", "2048", "-display", "none", "-nodefaults",
                "-device", "virtio-gpu-pci,xres=1600,yres=900", "-vnc", "unix:scanout.sock",
                "-serial", "stdio", "-monitor", "none", "-qmp", "unix:qmp.sock,server=on,wait=off",
                "-kernel", str(artifacts / "kernel"), "-initrd", str(artifacts / "initrd"),
                "-append", boot_parameters,
                "-drive", "file=system.img,format=raw,if=none,id=system",
                "-device", "virtio-blk-pci,drive=system",
                "-netdev", f"user,id=net,restrict=on,hostfwd=unix:{root / 'desktop.sock'}-:5900",
                "-device", "virtio-net-pci,netdev=net,romfile=",
            ], cwd=root, stdin=subprocess.DEVNULL, stdout=output, stderr=subprocess.STDOUT)
            try:
                wait_for(log, b"Ready!", qemu, 150)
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
    options = parser.parse_args()
    main(options.artifacts.resolve(), options.screenshot, options.legacy)
