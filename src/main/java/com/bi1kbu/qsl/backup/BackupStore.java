package com.bi1kbu.qsl.backup;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Archives are private server files, never ordinary public Halo attachments. */
@Component
public class BackupStore {
    private final Path root;

    public BackupStore(Environment environment) {
        root = Path.of(environment.getRequiredProperty("halo.work-dir"))
            .resolve("qsl-backups").toAbsolutePath().normalize();
    }

    public Path directory(String id) throws IOException {
        if (!id.matches("backup-[a-f0-9-]{36}")) { throw new IllegalArgumentException("Invalid backup ID"); }
        var path = root.resolve(id);
        safe(path);
        return path;
    }

    public Path create(String id) throws IOException {
        var path = directory(id);
        Files.createDirectories(root);
        return Files.createDirectory(path);
    }

    public Path archive(String id) throws IOException { return directory(id).resolve("archive.zip"); }
    public Path stage(String id) throws IOException { return directory(id).resolve("stage"); }

    public void clean(String id) throws IOException {
        var directory = directory(id);
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) { return; }
        try (var paths = Files.walk(directory)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                safe(path);
                Files.delete(path);
            }
        }
    }

    private void safe(Path path) throws IOException {
        if (!path.startsWith(root)) { throw new IOException("Backup path escaped private directory"); }
        Path current = path.getRoot();
        for (var segment : path) {
            current = current.resolve(segment);
            if (Files.isSymbolicLink(current)) { throw new IOException("Backup paths cannot use symbolic links"); }
        }
    }
}
