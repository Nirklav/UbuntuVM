import itertools
from heapq import nsmallest
import os
from pathlib import Path
import stat
import struct
import uuid


DIRECTORY = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
CHUNK = 64 * 1024
PAGE_SIZE = 200


def read_exact(source, size):
    data = bytearray()
    while len(data) < size:
        part = source.read(size - len(data))
        if not part:
            raise EOFError("Incomplete file transfer")
        data.extend(part)
    return data


def read_string(source):
    size, = struct.unpack("!H", read_exact(source, 2))
    if size > 4096:
        raise ValueError("File path too long")
    return read_exact(source, size).decode("utf-8")


def write_string(value):
    data = value.encode("utf-8")
    return struct.pack("!H", len(data)) + data


def entry_name(name):
    return (name not in ("", ".", "..") and "/" not in name and "\0" not in name
            and len(name.encode("utf-8")) <= 255)


def open_directory(path):
    directory = os.open(Path.home(), DIRECTORY)
    try:
        for name in path.split("/") if path else ():
            if not entry_name(name):
                raise ValueError("Invalid path")
            child = os.open(name, DIRECTORY, dir_fd=directory)
            os.close(directory)
            directory = child
        return directory
    except BaseException:
        os.close(directory)
        raise


def list_files(client, source):
    path = read_string(source)
    cursor = read_string(source)
    directory = open_directory(path)
    try:
        # Keep the reply and working memory bounded even in very large directories.
        def visible_entries():
            with os.scandir(directory) as children:
                for entry in children:
                    if entry.name <= cursor or entry.name.startswith("."):
                        continue
                    try:
                        if not entry_name(entry.name):
                            continue
                        is_dir = entry.is_dir(follow_symlinks=False)
                        if is_dir or entry.is_file(follow_symlinks=False):
                            yield entry.name, is_dir
                    except UnicodeError:
                        continue

        entries = nsmallest(PAGE_SIZE + 1, visible_entries())
        page = entries[:PAGE_SIZE]
        client.sendall(b"\x00" + struct.pack("!?H", len(entries) > PAGE_SIZE, len(page)))
        for name, is_dir in page:
            client.sendall(bytes((is_dir,)) + write_string(name))
    finally:
        os.close(directory)


def send_file(client, source):
    path, _, name = read_string(source).rpartition("/")
    if not entry_name(name):
        raise ValueError("Invalid filename")
    directory = open_directory(path)
    try:
        fd = os.open(name, os.O_RDONLY | os.O_NONBLOCK | os.O_NOFOLLOW, dir_fd=directory)
        with os.fdopen(fd, "rb") as file:
            if not stat.S_ISREG(os.fstat(file.fileno()).st_mode):
                raise ValueError("Not a regular file")
            client.sendall(b"\x00")
            while chunk := file.read(CHUNK):
                client.sendall(struct.pack("!I", len(chunk)) + chunk)
            client.sendall(struct.pack("!I", 0))
    finally:
        os.close(directory)


def receive_file(client, source):
    name = read_string(source)
    if not entry_name(name) or name.startswith("."):
        raise ValueError("Invalid filename")
    directory = open_directory("")
    try:
        for folder in ("Downloads", "Android"):
            try:
                os.mkdir(folder, mode=0o755, dir_fd=directory)
            except FileExistsError:
                pass
            child = os.open(folder, DIRECTORY, dir_fd=directory)
            os.close(directory)
            directory = child

        temporary = ".ubuntuvm-" + uuid.uuid4().hex
        fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600, dir_fd=directory)
        try:
            with os.fdopen(fd, "wb") as file:
                client.sendall(b"\x00")
                while size := struct.unpack("!I", read_exact(source, 4))[0]:
                    if size > CHUNK:
                        raise ValueError("Invalid chunk length")
                    file.write(read_exact(source, size))
                file.flush()
                os.fsync(file.fileno())

            stem, extension = os.path.splitext(name)
            for number in itertools.count(1):
                try:
                    os.link(temporary, name, src_dir_fd=directory, dst_dir_fd=directory)
                    break
                except FileExistsError:
                    suffix = f" ({number})".encode("ascii")
                    ending = extension.encode("utf-8")[:32].decode("utf-8", "ignore").encode("utf-8")
                    prefix = stem.encode("utf-8")[:255 - len(suffix) - len(ending)].decode("utf-8", "ignore")
                    name = prefix + (suffix + ending).decode("utf-8")
            os.fsync(directory)
        finally:
            os.unlink(temporary, dir_fd=directory)
        client.sendall(b"\x00")
    finally:
        os.close(directory)
