"""Boot Ubuntu and validate its private desktop transport using Linux-host QEMU."""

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


def verify_desktop(path, screenshot):
    with socket.socket(socket.AF_UNIX) as sock:
        sock.settimeout(15)
        sock.connect(str(path))
        with sock.makefile("rb") as stream:
            greeting = read_exact(stream, 12)
            assert greeting == b"RFB 003.008\n", greeting
            sock.sendall(greeting)
            count = read_exact(stream, 1)[0]
            assert 1 in read_exact(stream, count)
            sock.sendall(b"\x01")
            assert read_exact(stream, 4) == bytes(4)
            sock.sendall(b"\x01")
            width, height = struct.unpack(">HH", read_exact(stream, 4))
            assert (width, height) == (1600, 900), (width, height)
            read_exact(stream, 16)
            name_length, = struct.unpack(">I", read_exact(stream, 4))
            read_exact(stream, name_length)
            pixel_format = bytes((0, 0, 0, 0, 32, 24, 0, 1, 0, 255, 0, 255,
                                  0, 255, 16, 8, 0, 0, 0, 0))
            sock.sendall(pixel_format + struct.pack(">BBHii", 2, 0, 2, 0, -239))
            sock.sendall(struct.pack(">BBHHHH", 3, 0, 0, 0, width, height))
            rgb = bytearray(width * height * 3)
            frame_received = False
            cursor_received = False
            for _ in range(8):
                message, _, rectangles = struct.unpack(">BBH", read_exact(stream, 4))
                assert message == 0 and rectangles > 0
                for _ in range(rectangles):
                    x, y, w, h, encoding = struct.unpack(">HHHHi", read_exact(stream, 12))
                    if encoding == -239:
                        read_exact(stream, w * h * 4)
                        mask = read_exact(stream, ((w + 7) // 8) * h)
                        if w and h:
                            assert x < w and y < h
                            cursor_received = cursor_received or any(mask)
                        continue
                    assert encoding == 0 and x + w <= width and y + h <= height
                    for offset in range(h):
                        bgrx = read_exact(stream, w * 4)
                        start = ((y + offset) * width + x) * 3
                        end = start + w * 3
                        rgb[start:end:3] = bgrx[2::4]
                        rgb[start + 1:end:3] = bgrx[1::4]
                        rgb[start + 2:end:3] = bgrx[0::4]
                if not frame_received and len(set(rgb)) > 8:
                    frame_received = True
                    sock.sendall(struct.pack(">BBHH", 5, 0, width // 4, height // 3))
                if frame_received and cursor_received:
                    break
                sock.sendall(struct.pack(">BBHHHH", 3, 1, 0, 0, width, height))
            assert frame_received, "Xfce frame contains almost no color data"
            assert cursor_received, "TigerVNC did not send a separate cursor shape"
            if screenshot:
                screenshot.write_bytes(f"P6\n{width} {height}\n255\n".encode() + rgb)
            print(f"Received a nonblank Xfce frame at {width}x{height}", flush=True)
            print("Received the Ubuntu cursor shape separately from the desktop pixels.", flush=True)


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


def main(artifacts, screenshot):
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
        with log.open("wb") as output:
            qemu = subprocess.Popen([
                "qemu-system-aarch64", "-machine", "virt", "-accel", "tcg,thread=multi",
                "-cpu", "max", "-smp", "2", "-m", "2048", "-display", "none", "-nodefaults",
                "-serial", "stdio", "-monitor", "none", "-qmp", "unix:qmp.sock,server=on,wait=off",
                "-kernel", str(artifacts / "kernel"), "-initrd", str(artifacts / "initrd"),
                "-append", "root=/dev/vda rw rootwait console=ttyAMA0 systemd.journald.forward_to_console=1",
                "-drive", "file=system.img,format=raw,if=none,id=system",
                "-device", "virtio-blk-pci,drive=system",
                "-netdev", f"user,id=net,restrict=on,hostfwd=unix:{root / 'desktop.sock'}-:5900",
                "-device", "virtio-net-pci,netdev=net,romfile=",
            ], cwd=root, stdin=subprocess.DEVNULL, stdout=output, stderr=subprocess.STDOUT)
            try:
                wait_for(log, b"Ready!", qemu, 150)
                verify_desktop(root / "desktop.sock", screenshot)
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
    main(Path(sys.argv[1]).resolve(), Path(sys.argv[2]) if len(sys.argv) > 2 else None)
