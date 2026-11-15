package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.card.CardImage;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Unstructured;
import run.halo.app.infra.utils.JsonUtils;

/** Read-only, same-site image checks. Run on the migration's blocking worker under maintenance. */
public final class V2MigrationAttachments {
    private final ReactiveExtensionClient client;
    private final Environment environment;

    public V2MigrationAttachments(ReactiveExtensionClient client, Environment environment) {
        this.client = Objects.requireNonNull(client);
        this.environment = Objects.requireNonNull(environment);
    }

    /** Private control data; persisted in the authoritative migration plan, never in logs. */
    public record FileCheck(String attachmentName, String ownerName, String policyName, String mediaType,
                            String imagePath, String relativePath, long size, String sha256,
                            String attachmentSha256, String policySha256) {
        public FileCheck {
            requireName(attachmentName, null, "ATTACHMENT_NAME_INVALID");
            requireName(policyName, null, "POLICY_NAME_INVALID");
            if (mediaType == null || imagePath == null || relativePath == null || size < 0
                || !isHash(sha256) || !isHash(attachmentSha256) || !isHash(policySha256)) {
                throw invalid(null, attachmentName, "FILE_CHECK_INVALID");
            }
        }
        @Override public String toString() { return "FileCheck[private migration attachment]"; }
    }

    /** One check per attachment, even when several designs use that same original file. */
    public record Snapshot(Map<String, CardImage> imagesByDesign, List<FileCheck> files) {
        public Snapshot {
            if (imagesByDesign == null || files == null) { throw invalid(null, null, "SNAPSHOT_REQUIRED"); }
            var checks = new LinkedHashMap<String, FileCheck>();
            for (var check : files) {
                if (check == null || checks.putIfAbsent(check.attachmentName(), check) != null) {
                    throw invalid(null, null, "FILE_CHECK_DUPLICATE_OR_MISSING");
                }
            }
            var referenced = new HashSet<String>();
            for (var entry : imagesByDesign.entrySet()) {
                requireName(entry.getKey(), null, "SOURCE_NAME_INVALID");
                var image = entry.getValue();
                var check = image == null ? null : checks.get(image.attachmentName());
                if (check == null || !check.imagePath().equals(image.path())) {
                    throw invalid(entry.getKey(), null, "IMAGE_FILE_CHECK_MISMATCH");
                }
                referenced.add(image.attachmentName());
            }
            if (!referenced.equals(checks.keySet())) { throw invalid(null, null, "FILE_CHECK_UNREFERENCED"); }
            imagesByDesign = Collections.unmodifiableMap(new LinkedHashMap<>(imagesByDesign));
            files = List.copyOf(files);
        }
        @Override public String toString() { return "Snapshot[private migration attachments]"; }
    }

    /** The source snapshot separately freezes every design, including designs without an image. */
    public Snapshot capture(List<Unstructured> sources) {
        if (sources == null) { throw invalid(null, null, "SOURCES_REQUIRED"); }
        var images = new LinkedHashMap<String, CardImage>();
        var files = new LinkedHashMap<String, FileCheck>();
        var designs = new HashSet<String>();
        for (var source : sources) {
            if (source == null) { throw invalid(null, null, "SOURCE_REQUIRED"); }
            if (!"StationCard".equals(source.getKind())) { continue; }
            String sourceName = source.getMetadata() == null ? null : source.getMetadata().getName();
            requireName(sourceName, null, "SOURCE_NAME_INVALID");
            if (!(V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION).equals(source.getApiVersion())
                || !designs.add(sourceName)) {
                throw invalid(sourceName, null, "SOURCE_IDENTITY_INVALID");
            }
            JsonNode raw = JsonUtils.mapper().valueToTree(source.getData());
            if (!raw.path("spec").isObject()) { throw invalid(sourceName, null, "SOURCE_SPEC_REQUIRED"); }
            String name = text(raw, "/spec/imageAttachmentName", sourceName);
            String permalink = text(raw, "/spec/imagePermalink", sourceName);
            String thumbnail = text(raw, "/spec/imageThumbnailUrl", sourceName);
            if (name == null) {
                if (permalink != null || thumbnail != null) {
                    throw invalid(sourceName, null, "IMAGE_REFERENCE_UNRESOLVED");
                }
                continue;
            }
            requireName(name, sourceName, "ATTACHMENT_NAME_INVALID");
            FileCheck check = files.get(name);
            if (check == null) {
                check = inspect(sourceName, name);
                files.put(name, check);
            }
            // The current native attachment is authoritative; cached old domains are not fetched.
            images.put(sourceName, new CardImage(name, check.imagePath()));
        }
        return new Snapshot(images, new ArrayList<>(files.values()));
    }

    /** Re-read native metadata and original bytes before confirmation, continuation and completion. */
    public void verify(Snapshot snapshot) {
        if (snapshot == null) { throw invalid(null, null, "SNAPSHOT_REQUIRED"); }
        for (var expected : snapshot.files()) {
            String sourceName = snapshot.imagesByDesign().entrySet().stream()
                .filter(entry -> expected.attachmentName().equals(entry.getValue().attachmentName()))
                .map(Map.Entry::getKey).findFirst().orElseThrow();
            var current = inspect(sourceName, expected.attachmentName());
            if (!expected.equals(current)) { throw invalid(sourceName, expected.attachmentName(), "ATTACHMENT_CHANGED"); }
        }
    }

    private FileCheck inspect(String sourceName, String name) {
        Attachment attachment = fetch(Attachment.class, name, sourceName, name, "ATTACHMENT_READ_FAILED");
        if (attachment == null) { throw invalid(sourceName, name, "ATTACHMENT_MISSING"); }
        if (attachment.getMetadata() == null || !name.equals(attachment.getMetadata().getName())
            || attachment.getMetadata().getDeletionTimestamp() != null || attachment.getSpec() == null) {
            throw invalid(sourceName, name, "ATTACHMENT_INVALID");
        }
        String policyName = attachment.getSpec().getPolicyName();
        requireName(policyName, sourceName, "POLICY_NAME_INVALID");
        Policy policy = fetch(Policy.class, policyName, sourceName, name, "POLICY_READ_FAILED");
        if (policy == null || policy.getMetadata() == null || !policyName.equals(policy.getMetadata().getName())
            || policy.getMetadata().getDeletionTimestamp() != null || policy.getSpec() == null
            || !"local".equals(policy.getSpec().getTemplateName())) {
            throw invalid(sourceName, name, "LOCAL_POLICY_REQUIRED");
        }
        String imagePath = imagePath(attachment, sourceName, name);
        var annotations = attachment.getMetadata().getAnnotations();
        String relative = annotations == null ? null : annotations.get(Constant.LOCAL_REL_PATH_ANNO_KEY);
        requireRelativePath(relative, sourceName, name);
        // Halo's local handler maps attachments/upload/... to /upload/... using URI encoding.
        if (!("/" + relative).equals(URI.create(imagePath).getPath())) {
            throw invalid(sourceName, name, "IMAGE_LOCAL_PATH_MISMATCH");
        }
        Long expectedSize = attachment.getSpec().getSize();
        if (expectedSize == null || expectedSize < 0) { throw invalid(sourceName, name, "FILE_SIZE_UNKNOWN"); }
        var content = readFile(relative, expectedSize, sourceName, name);
        return new FileCheck(name, attachment.getSpec().getOwnerName(), policyName,
            attachment.getSpec().getMediaType(), imagePath, relative, content.size(), content.sha256(),
            metadataHash(attachment, sourceName, name), metadataHash(policy, sourceName, name));
    }

    private <T extends Extension> T fetch(Class<T> type, String id, String sourceName, String name, String code) {
        try { return client.fetch(type, id).block(); }
        catch (RuntimeException error) { throw invalid(sourceName, name, code); }
    }

    private static String imagePath(Attachment attachment, String sourceName, String name) {
        if (attachment.getSpec().getMediaType() == null || attachment.getStatus() == null
            || attachment.getStatus().getPermalink() == null) {
            throw invalid(sourceName, name, "IMAGE_METADATA_INCOMPLETE");
        }
        try {
            var media = MediaType.parseMediaType(attachment.getSpec().getMediaType());
            if (!"image".equalsIgnoreCase(media.getType()) || media.isWildcardSubtype()) {
                throw invalid(sourceName, name, "IMAGE_MEDIA_TYPE_INVALID");
            }
            URI uri = URI.create(attachment.getStatus().getPermalink());
            String scheme = uri.getScheme();
            boolean publicUrl = ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))
                && uri.getHost() != null && uri.getRawUserInfo() == null;
            boolean local = scheme == null && uri.getRawAuthority() == null;
            String path = uri.getRawPath();
            if (!(publicUrl || local) || path == null || !path.startsWith("/")
                || path.length() <= 1 || path.startsWith("//")) {
                throw invalid(sourceName, name, "IMAGE_PERMALINK_INVALID");
            }
            return path;
        } catch (IllegalArgumentException error) {
            if (error instanceof InvalidAttachments known) { throw known; }
            throw invalid(sourceName, name, "IMAGE_METADATA_INVALID");
        }
    }

    private record Content(long size, String sha256) { }

    private Content readFile(String relative, long expectedSize, String sourceName, String name) {
        String workDir = environment.getProperty("halo.work-dir");
        if (workDir == null || workDir.isBlank()) { throw invalid(sourceName, name, "WORK_DIR_REQUIRED"); }
        try {
            Path root = Path.of(workDir).resolve("attachments").toAbsolutePath().normalize();
            Path file = root.resolve(relative).normalize();
            if (!file.startsWith(root)) { throw invalid(sourceName, name, "LOCAL_PATH_ESCAPE"); }
            Path current = file.getRoot();
            for (Path part : file) {
                current = current.resolve(part);
                if (Files.isSymbolicLink(current)) { throw invalid(sourceName, name, "LOCAL_PATH_SYMLINK"); }
            }
            var before = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!before.isRegularFile()) { throw invalid(sourceName, name, "FILE_NOT_REGULAR"); }
            if (!file.toRealPath().equals(file)) { throw invalid(sourceName, name, "LOCAL_PATH_ESCAPE"); }
            if (before.size() != expectedSize) { throw invalid(sourceName, name, "FILE_SIZE_MISMATCH"); }
            var digest = digest();
            long count = 0;
            try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[32 * 1024];
                int n;
                while ((n = input.read(buffer)) != -1) {
                    if (n > expectedSize - count) { throw invalid(sourceName, name, "FILE_CHANGED_DURING_READ"); }
                    digest.update(buffer, 0, n);
                    count += n;
                }
            }
            var after = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!after.isRegularFile() || count != expectedSize || before.size() != after.size()
                || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || !Objects.equals(before.fileKey(), after.fileKey()) || !file.toRealPath().equals(file)) {
                throw invalid(sourceName, name, "FILE_CHANGED_DURING_READ");
            }
            return new Content(count, HexFormat.of().formatHex(digest.digest()));
        } catch (NoSuchFileException error) {
            throw invalid(sourceName, name, "FILE_MISSING");
        } catch (IOException | SecurityException | java.nio.file.InvalidPathException error) {
            throw invalid(sourceName, name, "FILE_READ_FAILED");
        }
    }

    private static void requireRelativePath(String value, String sourceName, String name) {
        if (value == null || !value.startsWith("upload/") || value.indexOf('\\') >= 0
            || value.indexOf(':') >= 0 || value.chars().anyMatch(Character::isISOControl)) {
            throw invalid(sourceName, name, "LOCAL_PATH_INVALID");
        }
        for (String part : value.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                throw invalid(sourceName, name, "LOCAL_PATH_INVALID");
            }
        }
    }

    private static String metadataHash(Extension value, String sourceName, String name) {
        try {
            return HexFormat.of().formatHex(digest().digest(JsonUtils.mapper().writeValueAsBytes(
                ordered(JsonUtils.mapper().valueToTree(value)))));
        } catch (IOException | IllegalArgumentException error) {
            throw invalid(sourceName, name, "ATTACHMENT_METADATA_INVALID");
        }
    }

    private static JsonNode ordered(JsonNode value) {
        if (value.isObject()) {
            var fields = new TreeMap<String, JsonNode>();
            value.fields().forEachRemaining(entry -> fields.put(entry.getKey(), entry.getValue()));
            var result = JsonUtils.mapper().createObjectNode();
            fields.forEach((key, child) -> result.set(key, ordered(child)));
            return result;
        }
        if (value.isArray()) {
            var result = JsonUtils.mapper().createArrayNode();
            value.forEach(child -> result.add(ordered(child)));
            return result;
        }
        return value;
    }

    private static String text(JsonNode raw, String path, String sourceName) {
        var value = raw.at(path);
        if (value.isMissingNode() || value.isNull()) { return null; }
        if (!value.isTextual()) { throw invalid(sourceName, null, "IMAGE_REFERENCE_INVALID"); }
        return value.textValue().isBlank() ? null : value.textValue();
    }

    private static void requireName(String value, String sourceName, String code) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,252}") || value.endsWith(".")) {
            throw invalid(sourceName, null, code);
        }
    }

    private static boolean isHash(String value) { return value != null && value.matches("[a-f0-9]{64}"); }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException error) { throw new IllegalStateException("SHA-256 unavailable", error); }
    }

    private static InvalidAttachments invalid(String sourceName, String attachmentName, String code) {
        return new InvalidAttachments(sourceName, attachmentName, code);
    }

    public static final class InvalidAttachments extends IllegalArgumentException {
        private final String sourceName;
        private final String attachmentName;
        private final String code;
        private InvalidAttachments(String sourceName, String attachmentName, String code) {
            // Identity fields are available to the authorised review UI; messages contain no private values.
            super("2.3.35 migration attachment requires review (" + code + ")");
            this.sourceName = sourceName;
            this.attachmentName = attachmentName;
            this.code = code;
        }
        public String sourceName() { return sourceName; }
        public String attachmentName() { return attachmentName; }
        public String code() { return code; }
    }
}
