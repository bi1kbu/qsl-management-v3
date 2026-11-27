package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.eqsl.render.EqslFont;
import com.bi1kbu.qsl.eqsl.render.EqslFontFiles;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.HashMap;
import java.util.Objects;
import java.net.URI;
import java.nio.channels.FileChannel;
import run.halo.app.extension.Metadata;
import run.halo.app.core.extension.service.AttachmentService;
import com.bi1kbu.qsl.importlog.ImportOriginals;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.ReactiveExtensionClient;

/** Blocking local attachment backup operations, for a dedicated background thread. */
public final class BackupFiles {
    public static final String ATTACHMENT_MISSING = "ATTACHMENT_MISSING";
    public static final String FILE_MISSING = "FILE_MISSING";
    private final ReactiveExtensionClient client;
    public static final String RESTORE_JOB_ANNOTATION = "qsl-management/restore-job-id";
    private final Environment environment;
    private final AttachmentService attachmentService;
    private final EqslFontFiles fontFiles;

    public BackupFiles(ReactiveExtensionClient client, Environment environment, AttachmentService attachmentService) {
        this.fontFiles = new EqslFontFiles(environment);
        this.client = client;
        this.environment = environment;
        this.attachmentService = attachmentService;
    }

    public int exportFont(EqslFont font, Path stage) throws IOException {
        byte[] bytes = fontFiles.read(font);
        Path target = fontArchivePath(stage, font);
        Files.createDirectories(target.getParent());
        Files.write(target, bytes, StandardOpenOption.CREATE_NEW);
        return bytes.length;
    }

    public static Path fontArchivePath(Path stage, EqslFont font) {
        String id = font.getMetadata().getName();
        if (!EqslFontFiles.validId(id)) { throw invalid("备份中的电子卡字体编号无效"); }
        return stage.resolve("fonts").resolve(id);
    }

    public void restoreFont(EqslFont font, Path stage) throws IOException {
        byte[] bytes = EqslFontFiles.readAt(fontArchivePath(stage, font), font);
        fontFiles.save(font, bytes);
    }

    public BackupManifest.AttachmentFile exportAttachment(String name, Path stageDir) throws IOException {
        validateName(name);
        var attachment = client.fetch(Attachment.class, name).block();
        if (attachment == null) {
            return new BackupManifest.AttachmentFile(name, null, null, null, null, null, 0, null, ATTACHMENT_MISSING);
        }
        if (attachment.getMetadata() == null || !name.equals(attachment.getMetadata().getName())
            || attachment.getSpec() == null || attachment.getSpec().getPolicyName() == null) {
            throw invalid("附件元数据无效");
        }
        Policy policy = client.fetch(Policy.class, attachment.getSpec().getPolicyName()).block();
        if (policy == null || policy.getSpec() == null || !"local".equals(policy.getSpec().getTemplateName())) {
            throw invalid("附件不是可用的Halo本地存储策略");
        }
        String relative = relativePath(attachment);
        Path source = localPath(relative);
        Path metadata = stagePath(stageDir, "attachments", name + ".json");
        BackupJson.write(metadata, attachment);
        String metadataSha256 = BackupArchive.sha256(metadata);
        String owner = attachment.getSpec().getOwnerName();
        if (!exists(source)) {
            return new BackupManifest.AttachmentFile(name, "attachments/" + name + ".json", metadataSha256, owner,
                relative, null, 0, null, FILE_MISSING);
        }
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            throw invalid("附件路径不是普通文件");
        }
        Path target = stagePath(stageDir, "files", name);
        MessageDigest digest = digest();
        long count = 0;
        try (InputStream input = new DigestInputStream(Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS), digest);
             OutputStream output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            byte[] buffer = new byte[32 * 1024];
            int n;
            while ((n = input.read(buffer)) != -1) {
                if (n > BackupArchive.DEFAULT_LIMIT - count) {
                    throw invalid("附件超过备份内容上限");
                }
                output.write(buffer, 0, n);
                count += n;
            }
        }
        return new BackupManifest.AttachmentFile(name, "attachments/" + name + ".json", metadataSha256, owner,
            relative, "files/" + name, count, HexFormat.of().formatHex(digest.digest()), null);
    }

    /** Checks an archive entry and target conflicts without changing the target. */
    public void preflightAttachment(BackupManifest.AttachmentFile entry, Path stageDir) throws IOException {
        validateArchiveAttachment(entry, stageDir);
        if (client.fetch(Attachment.class, entry.name()).block() != null) {
            throw invalid("目标已有同名附件: " + entry.name());
        }
        if (entry.relativePath() != null && exists(localPath(entry.relativePath()))) {
            throw invalid("目标附件文件路径已存在");
        }
    }

    /** Checks archive content without testing target conflicts, for resuming a restore. */
    public void validateArchiveAttachment(BackupManifest.AttachmentFile entry, Path stageDir) throws IOException {
        validateName(entry.name());
        if (ATTACHMENT_MISSING.equals(entry.missingReason())) {
            if (entry.metadataPath() != null || entry.metadataSha256() != null
                || entry.originalOwner() != null || entry.relativePath() != null
                || entry.filePath() != null || entry.sha256() != null || entry.size() != 0) {
                throw invalid("缺失附件清单无效");
            }
            return;
        }
        if (!("attachments/" + entry.name() + ".json").equals(entry.metadataPath())) {
            throw invalid("附件元数据路径无效");
        }
        Path metadataPath = stagePath(stageDir, "attachments", entry.name() + ".json");
        if (entry.metadataSha256() == null || !entry.metadataSha256().equals(BackupArchive.sha256(metadataPath))) {
            throw invalid("附件元数据摘要不匹配");
        }
        var attachment = BackupJson.read(metadataPath, Attachment.class);
        if (attachment.getMetadata() == null || !entry.name().equals(attachment.getMetadata().getName())
            || attachment.getSpec() == null
            || !java.util.Objects.equals(entry.originalOwner(), attachment.getSpec().getOwnerName())
            || !java.util.Objects.equals(entry.relativePath(), relativePath(attachment))) {
            throw invalid("附件元数据与清单不一致");
        }
        if (FILE_MISSING.equals(entry.missingReason())) {
            if (entry.filePath() != null || entry.sha256() != null || entry.size() != 0) {
                throw invalid("缺失文件清单无效");
            }
            return;
        }
        if (entry.missingReason() != null || !("files/" + entry.name()).equals(entry.filePath())
            || entry.size() < 0 || entry.size() > BackupArchive.DEFAULT_LIMIT || entry.sha256() == null) {
            throw invalid("附件文件清单无效");
        }
        Path file = stagePath(stageDir, "files", entry.name());
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
            || Files.size(file) != entry.size() || !entry.sha256().equals(BackupArchive.sha256(file))) {
            throw invalid("附件文件大小或摘要不匹配");
        }
    }

    public void restoreAttachment(BackupManifest.AttachmentFile entry, Path stageDir, String jobId,
                                  String actorUsername, String targetPolicyName) throws IOException {
        validateArchiveAttachment(entry, stageDir);
        validateName(jobId);
        if (actorUsername == null || actorUsername.isBlank() || targetPolicyName == null || targetPolicyName.isBlank()) {
            throw invalid("恢复操作者或目标策略缺失");
        }
        Policy policy = client.fetch(Policy.class, targetPolicyName).block();
        if (policy == null || policy.getSpec() == null || !"local".equals(policy.getSpec().getTemplateName())) {
            throw invalid("恢复目标策略不是Halo本地存储");
        }
        if (ATTACHMENT_MISSING.equals(entry.missingReason())) {
            if (client.fetch(Attachment.class, entry.name()).block() != null) {
                throw invalid("缺失附件的目标名称已被占用");
            }
            return;
        }
        Attachment expected = restoredAttachment(entry, stageDir, jobId, actorUsername, targetPolicyName);
        Attachment existing = client.fetch(Attachment.class, entry.name()).block();
        if (existing != null && !sameRestoredAttachment(existing, expected)) {
            throw invalid("目标附件已存在且不属于此恢复任务或内容不一致");
        }
        if (entry.missingReason() == null) {
            restoreFile(entry, stageDir, jobId);
        } else if (exists(localPath(entry.relativePath()))) {
            throw invalid("原本缺失的附件文件路径已被占用");
        }
        if (existing == null) {
            if (client.create(expected).block() == null) {
                throw invalid("创建恢复附件未返回结果");
            }
        }
    }

    private Attachment restoredAttachment(BackupManifest.AttachmentFile entry, Path stageDir,
                                          String jobId, String actor, String policy) throws IOException {
        Attachment original = BackupJson.read(stagePath(stageDir, "attachments", entry.name() + ".json"), Attachment.class);
        Map<String, String> oldAnnotations = original.getMetadata().getAnnotations();
        Map<String, String> annotations = new HashMap<>();
        annotations.put(Constant.LOCAL_REL_PATH_ANNO_KEY, entry.relativePath());
        if (oldAnnotations != null) {
            for (String key : new String[] {Constant.URI_ANNO_KEY, ImportOriginals.SOURCE_ATTACHMENT_ANNOTATION,
                com.bi1kbu.qsl.eqsl.card.EqslImages.MARKER_KEY, com.bi1kbu.qsl.eqsl.card.EqslImages.HASH_KEY}) {
                if (oldAnnotations.containsKey(key)) {
                    annotations.put(key, oldAnnotations.get(key));
                }
            }
        }
        annotations.put(RESTORE_JOB_ANNOTATION, jobId);
        var metadata = new Metadata();
        metadata.setName(entry.name());
        metadata.setLabels(original.getMetadata().getLabels());
        metadata.setAnnotations(annotations);
        var result = new Attachment();
        result.setMetadata(metadata);
        var spec = original.getSpec();
        spec.setOwnerName(actor);
        spec.setPolicyName(policy);
        spec.setGroupName(null);
        result.setSpec(spec);
        URI resolved = attachmentService.getPermalink(result).block();
        if (resolved == null || resolved.getRawPath() == null || !resolved.getRawPath().startsWith("/")) {
            throw invalid("无法解析恢复附件访问路径");
        }
        if (original.getStatus() != null && original.getStatus().getPermalink() != null) {
            URI prior;
            try {
                prior = URI.create(original.getStatus().getPermalink());
            } catch (IllegalArgumentException e) {
                throw invalid("原附件访问路径无效");
            }
            if (!Objects.equals(prior.getRawPath(), resolved.getRawPath())) {
                throw invalid("恢复附件访问路径与原路径不一致");
            }
        }
        var status = new Attachment.AttachmentStatus();
        status.setPermalink(resolved.toString());
        result.setStatus(status);
        return result;
    }

    private static boolean sameRestoredAttachment(Attachment actual, Attachment expected) {
        return actual.getMetadata() != null && expected.getMetadata().getName().equals(actual.getMetadata().getName())
            && actual.getMetadata().getDeletionTimestamp() == null
            && Objects.equals(actual.getMetadata().getAnnotations(), expected.getMetadata().getAnnotations())
            && Objects.equals(actual.getMetadata().getLabels(), expected.getMetadata().getLabels())
            && Objects.equals(actual.getSpec(), expected.getSpec())
            && actual.getStatus() != null && expected.getStatus() != null
            && Objects.equals(actual.getStatus().getPermalink(), expected.getStatus().getPermalink());
    }

    private record FileClaim(String jobId, String name, String relativePath, long size, String sha256) { }

    private void restoreFile(BackupManifest.AttachmentFile entry, Path stageDir, String jobId) throws IOException {
        Path destination = localPath(entry.relativePath());
        Path claims = stageDir.toAbsolutePath().normalize().resolveSibling(
            stageDir.getFileName().toString() + ".claims");
        createSafeDirectories(claims);
        Path claim = stagePath(claims, ".", entry.name() + ".json").normalize();
        Path partial = stagePath(claims, ".", entry.name() + ".partial").normalize();
        var expected = new FileClaim(jobId, entry.name(), entry.relativePath(), entry.size(), entry.sha256());
        if (exists(claim)) {
            if (!expected.equals(BackupJson.read(claim, FileClaim.class))) {
                throw invalid("恢复文件声明与任务不一致");
            }
        } else {
            if (exists(destination)) {
                throw invalid("目标附件文件路径已存在");
            }
            BackupJson.write(claim, expected);
            try (FileChannel channel = FileChannel.open(claim, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
        }
        if (exists(destination)) {
            if (!exists(partial) || !Files.isSameFile(destination, partial)
                || Files.size(destination) != entry.size()
                || !entry.sha256().equals(BackupArchive.sha256(destination))) {
                throw invalid("目标文件不属于本恢复任务或内容不一致");
            }
            return;
        }
        if (exists(partial)) {
            if (!Files.isRegularFile(partial, LinkOption.NOFOLLOW_LINKS) || Files.size(partial) != entry.size()
                || !entry.sha256().equals(BackupArchive.sha256(partial))) {
                Files.delete(partial);
            }
        }
        if (!exists(partial)) {
            Files.copy(stagePath(stageDir, "files", entry.name()), partial);
            try (FileChannel channel = FileChannel.open(partial, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            if (Files.size(partial) != entry.size() || !entry.sha256().equals(BackupArchive.sha256(partial))) {
                throw invalid("恢复临时文件校验失败");
            }
        }
        createSafeDirectories(destination.getParent());
        rejectSymlinks(destination);
        // Hard-link creation is atomic and cannot replace an existing destination.
        Files.createLink(destination, partial);
    }

    private String relativePath(Attachment attachment) {
        Map<String, String> annotations = attachment.getMetadata().getAnnotations();
        String relative = annotations == null ? null : annotations.get(Constant.LOCAL_REL_PATH_ANNO_KEY);
        if (relative == null || !relative.startsWith("upload/") || relative.indexOf('\\') >= 0
            || relative.indexOf(':') >= 0 || relative.indexOf('\0') >= 0) {
            throw invalid("附件本地路径无效");
        }
        for (String part : relative.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                throw invalid("附件本地路径无效");
            }
        }
        return relative;
    }

    private Path localPath(String relative) throws IOException {
        if (relative == null) {
            throw invalid("附件本地路径缺失");
        }
        Path root = Path.of(environment.getRequiredProperty("halo.work-dir")).resolve("attachments")
            .toAbsolutePath().normalize();
        Path target = root.resolve(relative).normalize();
        if (!target.startsWith(root)) {
            throw invalid("附件本地路径越界");
        }
        rejectSymlinks(target);
        return target;
    }

    private static Path stagePath(Path stage, String directory, String file) throws IOException {
        Path root = stage.toAbsolutePath().normalize();
        Path path = root.resolve(directory).resolve(file);
        rejectSymlinks(path);
        return path;
    }

    private static void createSafeDirectories(Path directory) throws IOException {
        Path current = directory.getRoot();
        for (Path part : directory) {
            current = current.resolve(part);
            try {
                Files.createDirectory(current);
            } catch (java.nio.file.FileAlreadyExistsException e) {
                if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                    throw invalid("附件目录路径无效");
                }
            }
        }
    }

    private static void rejectSymlinks(Path target) throws IOException {
        Path current = target.getRoot();
        for (Path part : target) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) {
                throw invalid("附件路径包含符号链接");
            }
        }
    }

    private static boolean exists(Path path) throws IOException {
        try {
            Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return true;
        } catch (java.nio.file.NoSuchFileException e) {
            return false;
        }
    }

    private static void validateName(String name) {
        if (name == null || !name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,252}") || name.endsWith(".")) {
            throw invalid("附件名称无效");
        }
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ResponseStatusException invalid(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }
}
