#!/usr/bin/python3
import hmac
import ipaddress
import os
from pathlib import Path
import re
import socketserver
import tempfile
import threading
import time


ADDRESS = ("10.0.2.15", 5903)
MAX_LINE = 1024
FALLBACK_DNS = ("10.0.2.3", "1.1.1.1", "8.8.8.8")
ZONEINFO_DIR = Path("/usr/share/zoneinfo")
TZ_PATTERN = re.compile(r"[A-Za-z0-9._+-]+(?:/[A-Za-z0-9._+-]+)*\Z")
MIN_EPOCH_USEC = 1_577_836_800_000_000  # 2020-01-01T00:00:00Z
MAX_EPOCH_USEC = 4_102_444_800_000_000  # 2100-01-01T00:00:00Z
CLOCK_STEP_THRESHOLD_SEC = 1.0
SYNC_LOCK = threading.Lock()


def valid_ipv4(value):
    try:
        address = ipaddress.IPv4Address(value)
    except ipaddress.AddressValueError:
        return None
    if address.is_loopback or address.is_unspecified:
        return None
    return str(address)


def apply_dns(raw_servers):
    servers = []
    seen = set()
    candidates = [item.strip() for item in raw_servers.split(",") if item.strip()] if raw_servers else []
    for candidate in candidates + list(FALLBACK_DNS):
        normalized = valid_ipv4(candidate)
        if normalized and normalized not in seen:
            seen.add(normalized)
            servers.append(normalized)
            if len(servers) >= 3:
                break
    content = "".join(f"nameserver {server}\n" for server in servers)
    target = Path("/etc/resolv.conf")
    try:
        if target.is_file() and not target.is_symlink() and target.read_text(encoding="ascii") == content:
            return
    except OSError:
        pass
    fd, temp_path = tempfile.mkstemp(prefix=".resolv.conf.", dir="/etc")
    try:
        os.chmod(fd, 0o644)
        with os.fdopen(fd, "w", encoding="ascii") as handle:
            handle.write(content)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temp_path, target)
    except BaseException:
        try:
            os.unlink(temp_path)
        except OSError:
            pass
        raise


def apply_timezone(tz_id):
    if not tz_id or not TZ_PATTERN.fullmatch(tz_id):
        return False
    if ".." in tz_id.split("/"):
        return False
    zone_path = (ZONEINFO_DIR / tz_id).resolve()
    try:
        zone_path.relative_to(ZONEINFO_DIR.resolve())
    except ValueError:
        return False
    if not zone_path.is_file():
        return False
    try:
        with zone_path.open("rb") as handle:
            if handle.read(4) != b"TZif":
                return False
    except OSError:
        return False
    localtime = Path("/etc/localtime")
    desired_link = f"/usr/share/zoneinfo/{tz_id}"
    try:
        if localtime.is_symlink() and os.readlink(localtime) == desired_link:
            return True
    except OSError:
        pass
    temp_link = f"/etc/.localtime.{os.getpid()}.{threading.get_ident()}"
    try:
        os.symlink(desired_link, temp_link)
        os.replace(temp_link, localtime)
    except BaseException:
        try:
            os.unlink(temp_link)
        except OSError:
            pass
        raise
    tz_file = Path("/etc/timezone")
    fd, temp_tz = tempfile.mkstemp(prefix=".timezone.", dir="/etc")
    try:
        os.chmod(fd, 0o644)
        with os.fdopen(fd, "w", encoding="ascii") as handle:
            handle.write(f"{tz_id}\n")
        os.replace(temp_tz, tz_file)
    except BaseException:
        try:
            os.unlink(temp_tz)
        except OSError:
            pass
        raise
    return True


def apply_time(epoch_usec_raw, tz_id):
    try:
        epoch_usec = int(epoch_usec_raw)
    except ValueError:
        return False
    if not (MIN_EPOCH_USEC <= epoch_usec <= MAX_EPOCH_USEC):
        return False
    target_sec = epoch_usec / 1_000_000.0
    if abs(target_sec - time.time()) >= CLOCK_STEP_THRESHOLD_SEC:
        time.clock_settime(time.CLOCK_REALTIME, target_sec)
    if tz_id:
        apply_timezone(tz_id)
    return True


class Request(socketserver.StreamRequestHandler):
    def handle(self):
        self.request.settimeout(5)
        auth = self.rfile.readline(MAX_LINE)
        if not hmac.compare_digest(auth, self.server.auth):
            return
        line = self.rfile.readline(MAX_LINE)
        if not line or not line.endswith(b"\n"):
            self.request.sendall(b"\x01")
            return
        try:
            command = line.decode("ascii").strip()
        except UnicodeDecodeError:
            self.request.sendall(b"\x01")
            return
        parts = command.split(" ")
        ok = False
        try:
            with SYNC_LOCK:
                if parts[0] == "DNS" and len(parts) <= 2:
                    apply_dns(parts[1] if len(parts) == 2 else "")
                    ok = True
                elif parts[0] == "TIME" and len(parts) in (2, 3):
                    ok = apply_time(parts[1], parts[2] if len(parts) == 3 else "")
        except OSError:
            ok = False
        self.request.sendall(b"\x00" if ok else b"\x01")


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True
    slots = threading.BoundedSemaphore(4)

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
    match = re.search(r"(?:^| )ubuntuvm\.sync_token=([0-9a-f]{32})(?= |$)",
                      Path("/proc/cmdline").read_text().strip())
    if match:
        with Server(ADDRESS, Request) as server:
            server.auth = f"UVSY1 {match[1]}\n".encode("ascii")
            server.serve_forever()
