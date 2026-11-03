package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BackupArchiveTest {
    @TempDir Path temp;

    @Test
    void preservesOriginalBytesAndHash() throws Exception {
        Path source = Files.createDirectory(temp.resolve("source"));
        Files.createDirectory(source.resolve("files"));
        byte[] bytes = {0, -1, 42, -128};
        Files.write(source.resolve("files/one"), bytes);
        Path zip = temp.resolve("backup.zip");
        var archive = new BackupArchive(4096, 4096);
        archive.create(source, zip);
        Path output = Files.createDirectory(temp.resolve("output"));
        archive.extract(zip, output);
        assertThat(Files.readAllBytes(output.resolve("files/one"))).isEqualTo(bytes);
        assertThat(BackupArchive.sha256(output.resolve("files/one")))
            .isEqualTo(BackupArchive.sha256(source.resolve("files/one")));
        assertThatThrownBy(() -> archive.create(source, zip)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> archive.extract(zip, output)).isInstanceOf(IOException.class);
    }

    @Test
    void limitsActualUncompressedAndArchiveBytesOnBothOperations() throws Exception {
        Path source = Files.createDirectory(temp.resolve("source"));
        Files.write(source.resolve("zero"), new byte[1000]);
        Path zip = temp.resolve("backup.zip");
        new BackupArchive(4096, 1000).create(source, zip);
        Path out = Files.createDirectory(temp.resolve("out"));
        assertThatThrownBy(() -> new BackupArchive(4096, 999).extract(zip, out))
            .isInstanceOf(IOException.class);
        Path out2 = Files.createDirectory(temp.resolve("out2"));
        assertThatThrownBy(() -> new BackupArchive(Files.size(zip) - 1, 2000).extract(zip, out2))
            .isInstanceOf(IOException.class);
        Path oversized = temp.resolve("oversized.zip");
        assertThatThrownBy(() -> new BackupArchive(30, 2000).create(source, oversized))
            .isInstanceOf(IOException.class);
        assertThat(Files.exists(oversized)).isFalse();
        assertThatThrownBy(() -> new BackupArchive(4096, 999).create(source, oversized))
            .isInstanceOf(IOException.class);
        assertThat(Files.exists(oversized)).isFalse();
    }

    @Test
    void rejectsUnsafeAndDuplicateEntriesAndCorruption() throws Exception {
        for (String name : new String[] {"../escape", "/absolute", "x\\escape", "C:/escape", "x/./escape"}) {
            Path zip = temp.resolve("bad.zip");
            writeZip(zip, name);
            Path out = Files.createTempDirectory(temp, "out");
            assertThatThrownBy(() -> new BackupArchive(4096, 4096).extract(zip, out))
                .isInstanceOf(IOException.class);
            Files.delete(zip);
        }
        Path zip = temp.resolve("duplicate.zip");
        try (var output = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (String name : new String[] {"one", "two"}) {
                output.putNextEntry(new ZipEntry(name));
                output.write(1);
                output.closeEntry();
            }
        }
        byte[] bytes = Files.readAllBytes(zip);
        byte[] from = "two".getBytes(StandardCharsets.UTF_8);
        byte[] to = "one".getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i <= bytes.length - from.length; i++) {
            if (Arrays.equals(Arrays.copyOfRange(bytes, i, i + from.length), from)) {
                System.arraycopy(to, 0, bytes, i, to.length);
            }
        }
        Files.write(zip, bytes);
        assertThatThrownBy(() -> new BackupArchive(4096, 4096).extract(zip,
            Files.createTempDirectory(temp, "dup"))).isInstanceOf(IOException.class);
        Files.write(zip, new byte[] {1, 2, 3});
        assertThatThrownBy(() -> new BackupArchive(4096, 4096).extract(zip,
            Files.createTempDirectory(temp, "corrupt"))).isInstanceOf(IOException.class);
    }

    @Test
    void rejectsSymbolicLinksInSourceAndDestination() throws Exception {
        Path source = Files.createDirectory(temp.resolve("source"));
        Path outside = Files.writeString(temp.resolve("outside"), "secret");
        try {
            Files.createSymbolicLink(source.resolve("link"), outside);
        } catch (UnsupportedOperationException | IOException | SecurityException e) {
            assumeTrue(false, "Symbolic links unavailable: " + e);
        }
        Path zip = temp.resolve("backup.zip");
        assertThatThrownBy(() -> new BackupArchive(4096, 4096).create(source, zip))
            .isInstanceOf(IOException.class);
        assertThat(Files.exists(zip)).isFalse();
        writeZip(zip, "file");
        Path link = temp.resolve("destlink");
        Files.createSymbolicLink(link, Files.createDirectory(temp.resolve("real")));
        assertThatThrownBy(() -> new BackupArchive(4096, 4096).extract(zip, link))
            .isInstanceOf(IOException.class);
    }

    private static void writeZip(Path path, String name) throws IOException {
        try (var zip = new ZipOutputStream(Files.newOutputStream(path))) {
            zip.putNextEntry(new ZipEntry(name));
            zip.write(1);
            zip.closeEntry();
        }
    }
}
