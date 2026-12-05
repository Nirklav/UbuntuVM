package dev.ubuntuvm.app;

import android.content.Context;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Objects;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

final class GuestDisk {
    static final int GIB = 1024 * 1024 * 1024;
    static final long BASE_SIZE = 4L * GIB;
    private static final int BUFFER_SIZE = 1024 * 1024;

    private GuestDisk() {}

    static File path(Context context) {
        return new File(context.getFilesDir(), "vm/system.img");
    }

    private static File restoreTemporary(Context context) {
        return new File(context.getFilesDir(), "vm/restore.img.part");
    }

    private static File stagedRestore(Context context) {
        return new File(context.getFilesDir(), "vm/restore.img");
    }

    private static File previousDisk(Context context) {
        return new File(context.getFilesDir(), "vm/system.img.rollback");
    }

    private static File restoreWithoutDisk(Context context) {
        return new File(context.getFilesDir(), "vm/restore-no-previous-disk");
    }

    static File existing(Context context) {
        File previous = previousDisk(context);
        if (previous.isFile() || restoreWithoutDisk(context).isFile()) return previous;
        File disk = path(context);
        if (disk.isFile()) return disk;
        File legacy = new File(context.getFilesDir(), "uml/system.img");
        return legacy.isFile() ? legacy : disk;
    }

    static String gib(long bytes) {
        return String.format(Locale.getDefault(), "%.2f", (double) bytes / GIB);
    }

    static boolean needsGrowth(File disk) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(disk, "r")) {
            // Older disks can still boot with whatever filesystem their kernel supports.
            return filesystemSize(file) < file.length();
        } catch (InvalidImage error) {
            return false;
        }
    }

    static void grow(Context context, long target) throws IOException {
        rollbackRestore(context);
        File existing = existing(context);
        if (!existing.isFile()) throw new IOException("No Ubuntu disk.");
        try (RandomAccessFile disk = new RandomAccessFile(existing, "rw");
             FileLock lock = lock(disk, false)) {
            filesystemSize(disk);
            if (target <= disk.length() || target % GIB != 0) throw new IOException("Invalid disk capacity.");
            disk.setLength(target);
            disk.getFD().sync();
        }
    }

    static void exportImage(Context context, Uri destination) throws IOException {
        boolean complete = false;
        try {
            rollbackRestore(context);
            try (RandomAccessFile disk = new RandomAccessFile(existing(context), "r");
                 FileLock lock = lock(disk, true);
                 GZIPOutputStream output = new GZIPOutputStream(new BufferedOutputStream(
                         Objects.requireNonNull(context.getContentResolver().openOutputStream(destination, "wt")),
                         BUFFER_SIZE), 64 * 1024)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                int count;
                while ((count = disk.read(buffer)) != -1) output.write(buffer, 0, count);
            }
            complete = true;
        } finally {
            if (!complete) {
                try {
                    DocumentsContract.deleteDocument(context.getContentResolver(), destination);
                } catch (IOException | RuntimeException error) {
                    Log.w("UbuntuVM", "Could not delete the incomplete backup", error);
                }
            }
        }
    }

    static void restore(Context context, Uri backup) throws IOException {
        rollbackRestore(context);
        File destination = path(context);
        Files.createDirectories(destination.getParentFile().toPath());
        File previous = existing(context);
        File temporary = restoreTemporary(context);
        try (RandomAccessFile original = previous.isFile() ? new RandomAccessFile(previous, "rw") : null;
             FileLock lock = original != null ? lock(original, false) : null) {
            try (InputStream selected = context.getContentResolver().openInputStream(backup);
                 DataInputStream source = new DataInputStream(new BufferedInputStream(
                         new GZIPInputStream(Objects.requireNonNull(selected), 64 * 1024), BUFFER_SIZE));
                 RandomAccessFile disk = new RandomAccessFile(temporary, "rw")) {
                disk.setLength(0);
                byte[] buffer = new byte[BUFFER_SIZE];
                source.readFully(buffer, 0, 2048);
                if (readFilesystemSize(buffer, 2048, 1024) < BASE_SIZE) throw new InvalidImage();
                disk.write(buffer, 0, 2048);
                long size = 2048;
                int count;
                while ((count = source.read(buffer)) != -1) {
                    size = Math.addExact(size, count);
                    int first = 0;
                    while (first < count && buffer[first] == 0) first++;
                    if (first == count) disk.seek(size);
                    else disk.write(buffer, 0, count);
                }
                disk.setLength(size);
                filesystemSize(disk);
                disk.getFD().sync();
            }
            Files.move(temporary.toPath(), stagedRestore(context).toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary.toPath());
        }
    }

    static boolean beginRestore(Context context) throws IOException {
        rollbackRestore(context);
        Files.deleteIfExists(restoreTemporary(context).toPath());
        File staged = stagedRestore(context);
        if (!staged.isFile()) return false;

        // Record the original state before changing the backing path used by UML.
        File previous = existing(context);
        try (RandomAccessFile disk = previous.isFile() ? new RandomAccessFile(previous, "rw") : null;
             FileLock lock = disk != null ? lock(disk, false) : null) {
            if (disk != null) {
                Files.move(previous.toPath(), previousDisk(context).toPath(), StandardCopyOption.ATOMIC_MOVE);
            } else {
                Files.createFile(restoreWithoutDisk(context).toPath());
            }
            Files.move(staged.toPath(), path(context).toPath(), StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException error) {
            try {
                rollbackRestore(context);
            } catch (IOException rollbackError) {
                error.addSuppressed(rollbackError);
            }
            throw error;
        }
        return true;
    }

    static void commitRestore(Context context) throws IOException {
        File previous = previousDisk(context);
        Files.delete((previous.isFile() ? previous : restoreWithoutDisk(context)).toPath());
    }

    static void rollbackRestore(Context context) throws IOException {
        File previous = previousDisk(context);
        File noPrevious = restoreWithoutDisk(context);
        if (!previous.isFile() && !noPrevious.isFile()) return;

        File candidate = path(context);
        // An orphaned UML supervisor may still have the candidate open after the app dies.
        try (RandomAccessFile disk = candidate.isFile() ? new RandomAccessFile(candidate, "rw") : null;
             FileLock lock = disk != null ? lock(disk, false) : null) {
            if (previous.isFile()) {
                Files.move(previous.toPath(), candidate.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.deleteIfExists(candidate.toPath());
                Files.delete(noPrevious.toPath());
            }
        }
    }

    private static FileLock lock(RandomAccessFile file, boolean shared) throws IOException {
        // UML UBD also takes a POSIX lock on its backing file.
        FileLock lock = file.getChannel().tryLock(0, Long.MAX_VALUE, shared);
        if (lock == null) throw new IOException("The Ubuntu disk is in use.");
        return lock;
    }

    private static long filesystemSize(RandomAccessFile file) throws IOException {
        if (file.length() < 2048 || file.length() % 512 != 0) throw new InvalidImage();
        byte[] superblock = new byte[1024];
        file.seek(1024);
        file.readFully(superblock);
        long size = readFilesystemSize(superblock, superblock.length, 0);
        if (size > file.length()) throw new InvalidImage();
        return size;
    }

    private static long readFilesystemSize(byte[] bytes, int length, int offset) throws IOException {
        if (length - offset < 1024) throw new InvalidImage();
        ByteBuffer data = ByteBuffer.wrap(bytes, offset, 1024).slice().order(ByteOrder.LITTLE_ENDIAN);
        int shift = data.getInt(24);
        if (data.getShort(56) != (short) 0xef53 || shift < 0 || shift > 6) throw new InvalidImage();
        long blocks = Integer.toUnsignedLong(data.getInt(4));
        if ((data.getInt(96) & 0x80) != 0) blocks |= Integer.toUnsignedLong(data.getInt(336)) << 32;
        int blockShift = 10 + shift;
        if (blocks <= 0 || blocks > (Long.MAX_VALUE >> blockShift)) throw new InvalidImage();
        return blocks << blockShift;
    }

    static final class InvalidImage extends IOException {
        InvalidImage() {
            super("Invalid Ubuntu disk image.");
        }
    }
}
