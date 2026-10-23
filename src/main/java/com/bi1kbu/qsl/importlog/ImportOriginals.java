package com.bi1kbu.qsl.importlog;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.json.JsonMapper;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.SystemSetting;
import com.bi1kbu.qsl.security.AccessControl;

/** Stores and reads source files through Halo's configured user-center attachment storage. */
@Component
public class ImportOriginals {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    public static final String SOURCE_ATTACHMENT_ANNOTATION = "qsl-management/source-attachment";
    public static final String SOURCE_ATTACHMENT_MARKER = "import-original-v1";

    private final AttachmentService attachmentService;
    private final ReactiveExtensionClient client;
    private final Environment environment;

    public ImportOriginals(AttachmentService attachmentService,
        ReactiveExtensionClient client,
        Environment environment) {
        this.attachmentService = attachmentService;
        this.client = client;
        this.environment = environment;
    }

    public Mono<Attachment> upload(AccessControl.Actor actor, FilePart filePart,
        String attachmentName) {
        if (actor == null || !StringUtils.hasText(actor.username())) {
            return Mono.error(new IllegalArgumentException("导入原件上传人不能为空"));
        }
        if (filePart == null || !StringUtils.hasText(filePart.filename())) {
            return Mono.error(new IllegalArgumentException("导入原件文件不能为空"));
        }
        if (!StringUtils.hasText(attachmentName) || attachmentName.contains("/")
            || attachmentName.contains("\\") || attachmentName.equals(".")
            || attachmentName.equals("..")) {
            return Mono.error(new IllegalArgumentException("导入原件附件名称无效"));
        }
        return uploadOptions()
            .flatMap(options -> client.get(Policy.class, options.policyName())
                .filter(policy -> policy.getSpec() != null
                    && "local".equals(policy.getSpec().getTemplateName()))
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                    "当前用户中心附件策略不是Halo本地存储，无法保存导入原件")))
                .flatMap(policy -> attachmentService.upload(actor.username(),
                    options.policyName(), options.groupName(), filePart, attachment -> {
                        var metadata = attachment.getMetadata();
                        metadata.setName(attachmentName);
                        var currentAnnotations = metadata.getAnnotations();
                        var annotations = currentAnnotations == null
                            ? new HashMap<String, String>()
                            : new HashMap<>(currentAnnotations);
                        metadata.setAnnotations(annotations);
                        annotations.put(SOURCE_ATTACHMENT_ANNOTATION, SOURCE_ATTACHMENT_MARKER);
                    })));
    }

    public Mono<byte[]> read(String attachmentName) {
        if (!StringUtils.hasText(attachmentName)) {
            return Mono.error(new IllegalArgumentException("导入原件附件名称不能为空"));
        }
        return client.fetch(Attachment.class, attachmentName)
            .filter(this::isSourceAttachment)
            .switchIfEmpty(Mono.error(missingOriginal()))
            .flatMap(attachment -> client.get(Policy.class,
                    attachment.getSpec().getPolicyName())
                .filter(policy -> policy.getSpec() != null
                    && "local".equals(policy.getSpec().getTemplateName()))
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                    "导入原件附件不再使用Halo本地存储")))
                .flatMap(policy -> readLocalAttachment(attachment)));
    }

    /** Returns the native link and on-disk presence without loading the source bytes. */
    public Mono<OriginalInfo> info(String attachmentName) {
        if (!StringUtils.hasText(attachmentName)) {
            return Mono.error(new IllegalArgumentException("导入原件附件名称不能为空"));
        }
        return client.fetch(Attachment.class, attachmentName)
            .filter(this::isSourceAttachment)
            .flatMap(attachment -> client.get(Policy.class,
                    attachment.getSpec().getPolicyName())
                .filter(policy -> policy.getSpec() != null
                    && "local".equals(policy.getSpec().getTemplateName()))
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                    "导入原件附件不再使用Halo本地存储")))
                .then(Mono.fromCallable(() -> inspectLocalAttachment(attachment))
                    .subscribeOn(Schedulers.boundedElastic()))
                .flatMap(state -> attachmentService.getPermalink(attachment)
                    .map(uri -> new OriginalInfo(attachmentName, true, state.exists(),
                        state.size(), uri))
                    .switchIfEmpty(Mono.fromSupplier(() -> new OriginalInfo(attachmentName,
                        true, state.exists(), state.size(), null)))))
            .switchIfEmpty(Mono.just(new OriginalInfo(attachmentName, false, false, null, null)));
    }

    private Mono<SystemSetting.Attachment.UploadOptions> uploadOptions() {
        return mergedSystemConfig().flatMap(config -> {
            var attachmentSettings = SystemSetting.get(config, SystemSetting.Attachment.GROUP,
                SystemSetting.Attachment.class);
            var ucOptions = attachmentSettings == null ? null : attachmentSettings.uc();
            if (ucOptions != null && StringUtils.hasText(ucOptions.policyName())) {
                return Mono.just(ucOptions);
            }
            var userSettings = SystemSetting.get(config, SystemSetting.User.GROUP,
                SystemSetting.User.class);
            var policyName = userSettings == null ? null : userSettings.getUcAttachmentPolicy();
            return StringUtils.hasText(policyName)
                ? Mono.just(SystemSetting.Attachment.UploadOptions.builder()
                    .policyName(policyName)
                    .build())
                : Mono.<SystemSetting.Attachment.UploadOptions>empty();
        })
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                "尚未配置Halo用户中心附件策略")));
    }

    private Mono<Map<String, String>> mergedSystemConfig() {
        var defaults = client.fetch(ConfigMap.class, SystemSetting.SYSTEM_CONFIG_DEFAULT)
            .defaultIfEmpty(emptyConfigMap());
        var overrides = client.fetch(ConfigMap.class, SystemSetting.SYSTEM_CONFIG);
        return Mono.zip(defaults, overrides)
            .map(tuple -> mergeConfig(tuple.getT1().getData(), tuple.getT2().getData()))
            .defaultIfEmpty(Map.of());
    }

    private static ConfigMap emptyConfigMap() {
        var config = new ConfigMap();
        config.setData(Map.of());
        return config;
    }

    private static Map<String, String> mergeConfig(Map<String, String> defaults,
        Map<String, String> overrides) {
        var merged = new LinkedHashMap<String, String>();
        if (defaults != null) {
            merged.putAll(defaults);
        }
        if (overrides != null) {
            overrides.forEach((group, overrideJson) -> {
                var defaultJson = merged.get(group);
                merged.put(group, merged.containsKey(group)
                    ? mergeJson(defaultJson, overrideJson) : overrideJson);
            });
        }
        return merged;
    }

    private static String mergeJson(String defaults, String overrides) {
        try {
            var defaultValue = JSON.readValue(defaults, Object.class);
            var overrideValue = JSON.readValue(overrides, Object.class);
            return JSON.writeValueAsString(deepMerge(defaultValue, overrideValue));
        } catch (Exception e) {
            throw new IllegalStateException("Halo系统附件配置JSON无效", e);
        }
    }

    private static Object deepMerge(Object defaults, Object overrides) {
        if (!(defaults instanceof Map<?, ?> defaultMap)
            || !(overrides instanceof Map<?, ?> overrideMap)) {
            return overrides;
        }
        var merged = new LinkedHashMap<String, Object>();
        defaultMap.forEach((key, value) -> merged.put((String) key, value));
        overrideMap.forEach((key, value) -> {
            var stringKey = (String) key;
            merged.put(stringKey, merged.containsKey(stringKey)
                ? deepMerge(merged.get(stringKey), value) : value);
        });
        return merged;
    }

    private Mono<byte[]> readLocalAttachment(Attachment attachment) {
        var annotations = attachment.getMetadata().getAnnotations();
        var relativePath = annotations == null ? null
            : annotations.get(Constant.LOCAL_REL_PATH_ANNO_KEY);
        if (!StringUtils.hasText(relativePath)) {
            return Mono.error(missingOriginal());
        }
        return Mono.fromCallable(() -> {
            Path path = localPath(relativePath);
            Path root = Path.of(environment.getRequiredProperty("halo.work-dir"))
                .resolve("attachments").toAbsolutePath().normalize();
            if (!Files.exists(root) || !Files.exists(path)) {
                throw missingOriginal();
            }
            Path realRoot = root.toRealPath();
            Path realPath = path.toRealPath();
            if (!realPath.startsWith(realRoot) || !Files.isRegularFile(realPath)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "导入原件附件路径无效");
            }
            try (var input = Files.newInputStream(realPath)) {
                // Bound the actual read, including a file changed after upload or while reading.
                byte[] bytes = input.readNBytes(ImportFiles.MAX_BYTES + 1);
                if (bytes.length > ImportFiles.MAX_BYTES) { throw ImportFiles.tooLarge(); }
                return bytes;
            } catch (IOException e) {
                throw new IllegalStateException("读取导入原件失败", e);
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private LocalFileState inspectLocalAttachment(Attachment attachment) {
        var annotations = attachment.getMetadata().getAnnotations();
        var relativePath = annotations == null ? null
            : annotations.get(Constant.LOCAL_REL_PATH_ANNO_KEY);
        if (!StringUtils.hasText(relativePath)) {
            return new LocalFileState(false, null);
        }
        Path path = localPath(relativePath);
        if (!Files.exists(path)) {
            return new LocalFileState(false, null);
        }
        try {
            Path root = Path.of(environment.getRequiredProperty("halo.work-dir"))
                .resolve("attachments").toAbsolutePath().normalize().toRealPath();
            Path realPath = path.toRealPath();
            if (!realPath.startsWith(root) || !Files.isRegularFile(realPath)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "导入原件附件路径无效");
            }
            return new LocalFileState(true, Files.size(realPath));
        } catch (IOException e) {
            throw new IllegalStateException("检查导入原件失败", e);
        }
    }

    private Path localPath(String relativePath) {
        Path root = Path.of(environment.getRequiredProperty("halo.work-dir"))
            .resolve("attachments").toAbsolutePath().normalize();
        Path path = root.resolve(relativePath).normalize();
        if (!path.startsWith(root)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "导入原件附件路径无效");
        }
        return path;
    }

    private boolean isSourceAttachment(Attachment attachment) {
        var metadata = attachment.getMetadata();
        var annotations = metadata == null ? null : metadata.getAnnotations();
        return metadata != null && metadata.getDeletionTimestamp() == null
            && attachment.getSpec() != null && annotations != null
            && SOURCE_ATTACHMENT_MARKER.equals(annotations.get(SOURCE_ATTACHMENT_ANNOTATION));
    }

    private static ResponseStatusException missingOriginal() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "导入原件附件不存在或已被删除");
    }

    public record OriginalInfo(String attachmentName, boolean attachmentExists,
                               boolean fileExists, Long fileSize, URI permalink) {
    }

    private record LocalFileState(boolean exists, Long size) {
    }
}
