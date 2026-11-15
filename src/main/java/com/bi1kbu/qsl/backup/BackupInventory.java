package com.bi1kbu.qsl.backup;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Streams individual Extensions to disk; no database-specific storage is exposed. */
public final class BackupInventory {
    private final ReactiveExtensionClient client;
    private final BackupFiles files;

    public BackupInventory(ReactiveExtensionClient client, BackupFiles files) {
        this.client = client;
        this.files = files;
    }

    public BackupManifest export(Path stage, Runnable checkRunning) throws IOException {
        Files.createDirectory(stage);
        Files.createDirectory(stage.resolve("data"));
        Files.createDirectory(stage.resolve("attachments"));
        Files.createDirectory(stage.resolve("files"));
        var records = new ArrayList<BackupManifest.RecordFile>();
        var names = new LinkedHashSet<String>();
        long size = 0;
        for (var type : BackupCatalog.types()) {
            String kind = BackupCatalog.kind(type);
            Files.createDirectory(stage.resolve("data").resolve(kind));
            for (var value : client.listAll(type, ListOptions.builder().build(),
                Sort.by("metadata.name")).toIterable()) {
                checkRunning.run();
                String name = name(value.getMetadata().getName());
                String relative = "data/" + kind + "/" + name + ".json";
                Path target = stage.resolve(relative);
                BackupJson.write(target, value);
                long length = Files.size(target);
                size = add(size, length);
                records.add(new BackupManifest.RecordFile(kind, name, relative, length,
                    BackupArchive.sha256(target)));
                names.addAll(BackupCatalog.collectAttachmentNames(value));
            }
        }
        var attachments = new ArrayList<BackupManifest.AttachmentFile>();
        for (String name : names) {
            checkRunning.run();
            var entry = files.exportAttachment(name, stage);
            attachments.add(entry);
            size = add(size, entry.size());
            if (entry.metadataPath() != null) { size = add(size, Files.size(stage.resolve(entry.metadataPath()))); }
        }
        var manifest = new BackupManifest(BackupManifest.FORMAT, Instant.now(), "2.23.2", records, attachments);
        BackupJson.write(stage.resolve("manifest.json"), manifest);
        add(size, Files.size(stage.resolve("manifest.json")));
        return manifest;
    }

    public BackupManifest validate(Path stage) throws IOException {
        var manifest = BackupJson.read(stage.resolve("manifest.json"), BackupManifest.class);
        if (manifest.format() != BackupManifest.FORMAT || manifest.createdAt() == null
            || manifest.records() == null || manifest.attachments() == null) {
            throw invalid("备份格式版本或清单无效");
        }
        var paths = new HashSet<String>();
        paths.add("manifest.json");
        var references = new HashSet<String>();
        for (var record : manifest.records()) {
            BackupCatalog.byKind(record.kind());
            String expected = "data/" + record.kind() + "/" + name(record.name()) + ".json";
            if (!expected.equals(record.path()) || !paths.add(expected) || record.size() < 0) {
                throw invalid("业务清单路径重复或无效");
            }
            var path = stage.resolve(expected);
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) != record.size()
                || !BackupArchive.sha256(path).equals(record.sha256())) {
                throw invalid("业务记录大小或摘要不一致: " + record.kind() + "/" + record.name());
            }
            var value = read(stage, record);
            if (value.getMetadata() == null || !record.name().equals(value.getMetadata().getName())
                || !record.kind().equals(value.getKind()) || !"qsl.halo.run/v1alpha1".equals(value.getApiVersion())
                || value.getMetadata().getDeletionTimestamp() != null) {
                throw invalid("业务记录身份或删除状态无效");
            }
            references.addAll(BackupCatalog.collectAttachmentNames(value));
        }
        var attachmentNames = new HashSet<String>();
        var physicalPaths = new HashSet<String>();
        for (var attachment : manifest.attachments()) {
            if (!attachmentNames.add(name(attachment.name()))) { throw invalid("附件清单名称重复"); }
            if (attachment.metadataPath() != null && !paths.add(attachment.metadataPath())) {
                throw invalid("附件清单路径重复");
            }
            if (attachment.filePath() != null && !paths.add(attachment.filePath())) { throw invalid("附件文件路径重复"); }
            if (attachment.relativePath() != null && !physicalPaths.add(attachment.relativePath())) {
                throw invalid("多个附件占用同一本地文件路径，请先整理源站附件");
            }
            files.validateArchiveAttachment(attachment, stage);
        }
        if (!references.equals(attachmentNames)) { throw invalid("附件清单未完整对应业务的当前和历史引用"); }
        try (var actual = Files.walk(stage)) {
            Set<String> present = new HashSet<>();
            for (var path : actual.filter(Files::isRegularFile).toList()) {
                present.add(stage.relativize(path).toString().replace('\\', '/'));
            }
            if (!paths.equals(present)) { throw invalid("备份包含未列入清单的文件或缺少必要文件"); }
        }
        return manifest;
    }

    public Extension read(Path stage, BackupManifest.RecordFile record) throws IOException {
        return BackupJson.read(stage.resolve(record.path()), BackupCatalog.byKind(record.kind()));
    }

    public void requireEmpty() {
        requireEmpty(BackupCatalog.types());
    }

    public void requireEmptyBusiness() {
        requireEmpty(BackupCatalog.businessTypes());
    }

    private void requireEmpty(List<Class<? extends Extension>> types) {
        for (var type : types) {
            if (Boolean.TRUE.equals(client.listAll(type, ListOptions.builder().build(), Sort.unsorted()).hasElements().block())) {
                throw invalid("目标已有QSL业务数据，不能恢复: " + BackupCatalog.kind(type));
            }
        }
    }

    private static long add(long total, long size) {
        if (size < 0 || size > BackupArchive.DEFAULT_LIMIT - total) { throw invalid("备份内容超过1 GiB上限"); }
        return total + size;
    }

    private static String name(String name) {
        if (name == null || !name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,252}") || name.endsWith(".")) {
            throw invalid("备份对象名称无效");
        }
        return name;
    }

    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
