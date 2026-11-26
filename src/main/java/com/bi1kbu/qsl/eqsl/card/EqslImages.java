package com.bi1kbu.qsl.eqsl.card;

import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.eqsl.mail.EqslMimeComposer;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.core.env.Environment;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.SystemSetting;
import tools.jackson.databind.json.JsonMapper;

/** Ordinary public Halo attachments, with immutable names and verified local content on every send. */
@Component
public class EqslImages {
    public static final String MARKER_KEY = "qsl-management/eqsl-image";
    public static final String MARKER = "generated-png-v1";
    public static final String HASH_KEY = "qsl-management/eqsl-image-sha256";
    private static final byte[] SIGNATURE = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final AttachmentService attachments;
    private final ReactiveExtensionClient client;
    private final Environment environment;
    private final EqslOperations operations;

    public EqslImages(AttachmentService attachments, ReactiveExtensionClient client, Environment environment, EqslOperations operations) {
        this.attachments = attachments; this.client = client; this.environment = environment; this.operations = operations;
    }

    /** Caller holds EqslOperations across upload and the subsequent business reference write. */
    public Mono<EqslCard.Png> save(Actor actor, String name, EqslCard.QsoSnapshot qso, byte[] renderedPng) {
        if (name == null || !name.matches("eqsl-png-[a-f0-9-]{36}") || actor == null || actor.username() == null) {
            return Mono.error(new IllegalArgumentException("电子卡图片保存上下文无效"));
        }
        if (renderedPng == null || renderedPng.length < 33 || renderedPng.length > EqslMimeComposer.MAX_PNG_BYTES
            || !Arrays.equals(renderedPng, 0, SIGNATURE.length, SIGNATURE, 0, SIGNATURE.length)) {
            return Mono.error(new IllegalArgumentException("须提供渲染器生成的有效大小 PNG"));
        }
        // Full PNG validation belongs to the renderer; this boundary retains and verifies its exact output.
        byte[] bytes = renderedPng.clone();
        String digest = sha256(bytes);
        return client.fetch(Attachment.class, name).flatMap(existing -> {
            // Restore assigns attachment ownership to the restoring administrator. The fixed
            // snapshot name, plugin marker, digest and local bytes establish replay identity.
            if (!marked(existing) || !digest.equals(existing.getMetadata().getAnnotations().get(HASH_KEY))) {
                return Mono.error(conflict("电子卡图片附件编号已被其他内容占用"));
            }
            return reference(existing, digest, bytes.length).flatMap(png -> read(png).thenReturn(png));
        }).switchIfEmpty(Mono.defer(() -> {
            String fileName = fileName(qso);
            return options().flatMap(options -> localPolicy(options.policyName())
                .then(operations.write(attachments.upload(actor.username(), options.policyName(), options.groupName(),
                    new PngPart(fileName, bytes), attachment -> {
                        attachment.getMetadata().setName(name);
                        attachment.getSpec().setDisplayName(fileName);
                        var annotations = attachment.getMetadata().getAnnotations() == null ? new HashMap<String, String>()
                            : new HashMap<>(attachment.getMetadata().getAnnotations());
                        annotations.put(MARKER_KEY, MARKER); annotations.put(HASH_KEY, digest);
                        attachment.getMetadata().setAnnotations(annotations);
                    })))
                .flatMap(saved -> reference(saved, digest, bytes.length)));
        }));
    }

    public static String fileName(EqslCard.QsoSnapshot qso) {
        var data = qso.data();
        String recipient = data.callSubject() == null || data.callSubject().isBlank() ? data.call() : data.callSubject();
        return fileNameCallsign(recipient) + "-" + fileNameCallsign(data.stationCallsign()) + "-eQSL.png";
    }

    private static String fileNameCallsign(String callsign) {
        int suffix = callsign.indexOf('/');
        String subject = suffix < 0 ? callsign : callsign.substring(0, suffix);
        return subject.strip().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9_-]", "_");
    }

    public Mono<byte[]> read(EqslCard.Png png) {
        return client.fetch(Attachment.class, png.image().attachmentName()).filter(EqslImages::marked)
            .switchIfEmpty(Mono.error(conflict("电子卡原图附件不存在或已被更改")))
            .flatMap(attachment -> {
                if (!png.sha256().equals(attachment.getMetadata().getAnnotations().get(HASH_KEY))) {
                    return Mono.error(conflict("电子卡原图摘要已改变，不能发送替代文件"));
                }
                return localPolicy(attachment.getSpec().getPolicyName())
                    .then(reference(attachment, png.sha256(), png.bytes()))
                    .flatMap(current -> current.image().path().equals(png.image().path())
                        ? Mono.fromCallable(() -> readLocal(attachment, png)).subscribeOn(Schedulers.boundedElastic())
                        : Mono.error(conflict("电子卡原图路径已改变，不能发送替代文件")));
            });
    }

    private byte[] readLocal(Attachment attachment, EqslCard.Png expected) throws IOException {
        String relative = attachment.getMetadata().getAnnotations().get(Constant.LOCAL_REL_PATH_ANNO_KEY);
        if (relative == null || !relative.startsWith("upload/") || relative.contains("\\") || relative.contains(":") || relative.indexOf('\0') >= 0) {
            throw conflict("电子卡原图本地路径无效");
        }
        for (String part : relative.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) { throw conflict("电子卡原图本地路径无效"); }
        }
        Path root = Path.of(environment.getRequiredProperty("halo.work-dir")).resolve("attachments").toAbsolutePath().normalize();
        Path path = root.resolve(relative).normalize();
        if (!path.startsWith(root)) { throw conflict("电子卡原图路径越界"); }
        Path current = path.getRoot();
        for (Path part : path) { current = current.resolve(part); if (Files.isSymbolicLink(current)) { throw conflict("电子卡原图路径包含符号链接"); } }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) { throw conflict("电子卡原图文件不存在"); }
        byte[] bytes;
        try (var stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) { bytes = stream.readNBytes(EqslMimeComposer.MAX_PNG_BYTES + 1); }
        if (bytes.length != expected.bytes() || bytes.length > EqslMimeComposer.MAX_PNG_BYTES || !sha256(bytes).equals(expected.sha256())) {
            throw conflict("电子卡原图内容已改变，不能发送替代文件");
        }
        return bytes;
    }

    private Mono<EqslCard.Png> reference(Attachment attachment, String digest, long length) {
        return attachments.getPermalink(attachment).filter(uri -> safePath(uri) != null)
            .map(uri -> new EqslCard.Png(new CardImage(attachment.getMetadata().getName(), safePath(uri)), digest, length))
            .switchIfEmpty(Mono.error(conflict("电子卡附件未取得可用路径，请稍后重试原请求")));
    }

    private Mono<Policy> localPolicy(String name) {
        if (name == null || name.isBlank()) { return Mono.error(conflict("尚未配置 Halo 本地附件策略")); }
        return client.fetch(Policy.class, name).filter(policy -> policy.getSpec() != null && "local".equals(policy.getSpec().getTemplateName()))
            .switchIfEmpty(Mono.error(conflict("电子卡图片须保存到 Halo 本地附件策略")));
    }

    private Mono<SystemSetting.Attachment.UploadOptions> options() {
        return Mono.zip(client.fetch(ConfigMap.class, SystemSetting.SYSTEM_CONFIG_DEFAULT).defaultIfEmpty(emptyConfig()),
                client.fetch(ConfigMap.class, SystemSetting.SYSTEM_CONFIG).defaultIfEmpty(emptyConfig()))
            .map(pair -> merge(pair.getT1().getData(), pair.getT2().getData()))
            .flatMap(config -> {
                var attachment = SystemSetting.get(config, SystemSetting.Attachment.GROUP, SystemSetting.Attachment.class);
                if (attachment != null && attachment.uc() != null && attachment.uc().policyName() != null && !attachment.uc().policyName().isBlank()) {
                    return Mono.just(attachment.uc());
                }
                var user = SystemSetting.get(config, SystemSetting.User.GROUP, SystemSetting.User.class);
                String legacy = user == null ? null : user.getUcAttachmentPolicy();
                return legacy == null || legacy.isBlank() ? Mono.error(conflict("尚未配置 Halo 用户中心附件策略"))
                    : Mono.just(SystemSetting.Attachment.UploadOptions.builder().policyName(legacy).build());
            });
    }

    private static Map<String, String> merge(Map<String, String> defaults, Map<String, String> overrides) {
        var merged = new LinkedHashMap<String, String>();
        if (defaults != null) { merged.putAll(defaults); }
        if (overrides != null) { overrides.forEach((key, value) -> merged.merge(key, value, (before, after) ->
            JSON.writeValueAsString(deepMerge(JSON.readValue(before, Object.class), JSON.readValue(after, Object.class))))); }
        return merged;
    }
    private static Object deepMerge(Object before, Object after) {
        if (!(before instanceof Map<?, ?> old) || !(after instanceof Map<?, ?> next)) { return after; }
        var result = new LinkedHashMap<String, Object>(); old.forEach((key, value) -> result.put((String) key, value));
        next.forEach((key, value) -> result.put((String) key, result.containsKey(key) ? deepMerge(result.get(key), value) : value));
        return result;
    }
    private static ConfigMap emptyConfig() { var value = new ConfigMap(); value.setData(Map.of()); return value; }
    public static boolean marked(Attachment value) {
        return value.getMetadata().getDeletionTimestamp() == null && value.getSpec() != null
            && "image/png".equalsIgnoreCase(value.getSpec().getMediaType()) && value.getMetadata().getAnnotations() != null
            && MARKER.equals(value.getMetadata().getAnnotations().get(MARKER_KEY));
    }
    private static String safePath(URI uri) {
        return uri != null && uri.getRawPath() != null && uri.getRawPath().startsWith("/") && uri.getRawUserInfo() == null
            && (uri.getScheme() == null || uri.getScheme().equals("http") || uri.getScheme().equals("https")) ? uri.getRawPath() : null;
    }
    static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException failure) { throw new IllegalStateException("SHA-256 unavailable", failure); }
    }
    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }

    private record PngPart(String filename, byte[] bytes) implements FilePart {
        @Override public String name() { return "file"; }
        @Override public HttpHeaders headers() { var headers = new HttpHeaders(); headers.setContentType(MediaType.IMAGE_PNG); headers.setContentLength(bytes.length); return headers; }
        @Override public Flux<DataBuffer> content() { return Flux.defer(() -> Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(bytes))); }
        @Override public Mono<Void> transferTo(Path destination) { return Mono.fromRunnable(() -> {
            try { Files.write(destination, bytes); } catch (IOException failure) { throw new IllegalStateException("写入电子卡附件失败", failure); }
        }).subscribeOn(Schedulers.boundedElastic()).then(); }
        @Override public Mono<Void> delete() { return Mono.empty(); }
    }
}
