package com.bi1kbu.qsl.backup;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Streaming ZIP operations on private staging directories; callers validate archive contents. */
public final class BackupArchive {
    public static final long DEFAULT_LIMIT = 1024L * 1024 * 1024;
    private static final int BUFFER_SIZE = 32 * 1024;
    private final long zipLimit;
    private final long contentLimit;

    public BackupArchive() {
        this(DEFAULT_LIMIT, DEFAULT_LIMIT);
    }

    BackupArchive(long zipLimit, long contentLimit) {
        if (zipLimit < 0 || contentLimit < 0) {
            throw new IllegalArgumentException("Limits must be nonnegative");
        }
        this.zipLimit = zipLimit;
        this.contentLimit = contentLimit;
    }

    /** Writes a new archive. A failed write removes the incomplete output. */
    public void create(Path source, Path archive) throws IOException {
        requireDirectory(source);
        Path root = source.toAbsolutePath().normalize();
        if (archive.toAbsolutePath().normalize().startsWith(root)) {
            throw new IOException("Archive must be outside source directory");
        }
        boolean created = false;
        try {
            OutputStream file = Files.newOutputStream(archive, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE);
            created = true;
            try (var zip = new ZipOutputStream(new LimitedOutputStream(file, zipLimit));
                 var paths = Files.walk(root)) {
                long[] total = {0};
                var iterator = paths.iterator();
                while (iterator.hasNext()) {
                    Path path = iterator.next();
                    if (path.equals(root)) {
                        continue;
                    }
                    if (Files.isSymbolicLink(path)) {
                        throw new IOException("Symbolic link in source: " + path);
                    }
                    if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                        continue;
                    }
                    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("Non-regular source file: " + path);
                    }
                    String name = root.relativize(path).toString().replace(path.getFileSystem().getSeparator(), "/");
                    validateName(name, false);
                    zip.putNextEntry(new ZipEntry(name));
                    try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                        copyWithLimit(input, zip, total, contentLimit, null);
                    }
                    zip.closeEntry();
                }
            }
        } catch (IOException | RuntimeException e) {
            if (created) {
                try {
                    Files.deleteIfExists(archive);
                } catch (IOException cleanup) {
                    e.addSuppressed(cleanup);
                }
            }
            throw e;
        }
    }

    /** Extracts into an existing, empty private directory. A failure leaves partial files for caller cleanup. */
    public void extract(Path archive, Path destination) throws IOException {
        if (!Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS) || Files.size(archive) > zipLimit) {
            throw new IOException("Invalid or oversized archive");
        }
        requireDirectory(destination);
        try (var children = Files.list(destination)) {
            if (children.findAny().isPresent()) {
                throw new IOException("Destination must be empty");
            }
        }
        Path root = destination.toAbsolutePath().normalize();
        Set<String> names = new HashSet<>();
        long[] total = {0};
        try (var zip = new ZipFile(archive.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = validateName(entry.getName(), entry.isDirectory());
                if (!names.add(name)) {
                    throw new IOException("Duplicate archive entry: " + name);
                }
                Path target = root.resolve(name).normalize();
                if (!target.startsWith(root)) {
                    throw new IOException("Entry escapes destination");
                }
                if (entry.isDirectory()) {
                    if (entry.getSize() != 0 || entry.getCrc() != 0) {
                        throw new IOException("Invalid directory entry: " + name);
                    }
                    try (var input = zip.getInputStream(entry)) {
                        if (input.read() != -1) {
                            throw new IOException("Invalid directory entry: " + name);
                        }
                    }
                    ensureDirectories(root, target);
                } else {
                    ensureDirectories(root, target.getParent());
                    CRC32 crc = new CRC32();
                    long size;
                    try (var input = zip.getInputStream(entry);
                         var output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW,
                             StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                        size = copyWithLimit(input, output, total, contentLimit, crc);
                    }
                    if (entry.getSize() != size || entry.getCrc() != crc.getValue()) {
                        throw new IOException("Corrupt archive entry: " + name);
                    }
                }
            }
        }
    }

    public static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                int n;
                while ((n = input.read(buffer)) != -1) {
                    digest.update(buffer, 0, n);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static long copyWithLimit(InputStream input, OutputStream output, long[] total,
                                     long limit, CRC32 crc) throws IOException {
        byte[] buffer = new byte[BUFFER_SIZE];
        long size = 0;
        int n;
        while ((n = input.read(buffer)) != -1) {
            if (n > limit - total[0]) {
                throw new IOException("Uncompressed content exceeds limit");
            }
            output.write(buffer, 0, n);
            total[0] += n;
            size += n;
            if (crc != null) {
                crc.update(buffer, 0, n);
            }
        }
        return size;
    }

    private static String validateName(String name, boolean directory) throws IOException {
        if (directory && name.endsWith("/")) {
            name = name.substring(0, name.length() - 1);
        }
        if (name.isEmpty() || name.startsWith("/") || name.indexOf('\\') >= 0
            || name.indexOf(':') >= 0 || name.indexOf('\0') >= 0) {
            throw new IOException("Invalid archive path");
        }
        for (String component : name.split("/", -1)) {
            if (component.isEmpty() || component.equals(".") || component.equals("..")) {
                throw new IOException("Invalid archive path: " + name);
            }
        }
        return name;
    }

    private static void requireDirectory(Path path) throws IOException {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Expected private directory: " + path);
        }
    }

    private static void ensureDirectories(Path root, Path directory) throws IOException {
        Path current = root;
        for (Path part : root.relativize(directory)) {
            current = current.resolve(part);
            try {
                Files.createDirectory(current);
            } catch (java.nio.file.FileAlreadyExistsException e) {
                requireDirectory(current);
            }
        }
    }

    private static final class LimitedOutputStream extends FilterOutputStream {
        private final long limit;
        private long count;

        private LimitedOutputStream(OutputStream output, long limit) {
            super(output);
            this.limit = limit;
        }

        @Override
        public void write(int value) throws IOException {
            if (count == limit) {
                throw new IOException("Archive exceeds limit");
            }
            out.write(value);
            count++;
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            if (length > limit - count) {
                throw new IOException("Archive exceeds limit");
            }
            out.write(bytes, offset, length);
            count += length;
        }
    }
}
