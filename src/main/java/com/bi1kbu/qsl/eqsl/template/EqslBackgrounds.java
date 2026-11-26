package com.bi1kbu.qsl.eqsl.template;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Locale;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.ReactiveExtensionClient;

/** Reads verified Halo local files only; public attachment URLs are never fetched. */
@Component
public class EqslBackgrounds {
    static final int MAX_SOURCE_BYTES = 20 * 1024 * 1024;
    private final ReactiveExtensionClient client;
    private final CardImageService images;
    private final Environment environment;

    public EqslBackgrounds(ReactiveExtensionClient client, CardImageService images, Environment environment) {
        this.client = client;
        this.images = images;
        this.environment = environment;
    }

    public Mono<CardImage> select(Actor actor, String attachmentName) {
        return images.select(actor, attachmentName).flatMap(image -> load(image).thenReturn(image));
    }

    public Mono<BufferedImage> loadSelected(Actor actor, String attachmentName) {
        return images.select(actor, attachmentName).flatMap(this::load);
    }

    public Mono<BufferedImage> load(CardImage image) {
        return client.fetch(Attachment.class, image.attachmentName())
            .filter(attachment -> attachment.getMetadata().getDeletionTimestamp() == null && attachment.getSpec() != null)
            .switchIfEmpty(Mono.error(unavailable("底图附件不存在或已删除")))
            .flatMap(attachment -> {
                String type = attachment.getSpec().getMediaType();
                if (!("image/png".equalsIgnoreCase(type) || "image/jpeg".equalsIgnoreCase(type))) {
                    return Mono.error(InputText.invalid("电子卡底图只支持 PNG 或 JPEG 图片"));
                }
                if (attachment.getStatus() == null || attachment.getStatus().getPermalink() == null
                    || !samePath(attachment.getStatus().getPermalink(), image.path())) {
                    return Mono.error(unavailable("底图路径已改变，请重新选择图片"));
                }
                String policyName = attachment.getSpec().getPolicyName();
                if (policyName == null) { return Mono.error(unavailable("底图存储策略缺失")); }
                return client.fetch(Policy.class, policyName)
                    .filter(policy -> policy.getSpec() != null && "local".equals(policy.getSpec().getTemplateName()))
                    .switchIfEmpty(Mono.error(InputText.invalid("电子卡底图须使用 Halo 本地附件存储策略")))
                    .then(Mono.fromCallable(() -> read(attachment)).subscribeOn(Schedulers.boundedElastic()));
            }).onErrorMap(IOException.class, error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "底图文件读取失败，请检查本地附件", error));
    }

    private BufferedImage read(Attachment attachment) throws IOException {
        var annotations = attachment.getMetadata().getAnnotations();
        String relative = annotations == null ? null : annotations.get(Constant.LOCAL_REL_PATH_ANNO_KEY);
        if (relative == null || !relative.startsWith("upload/") || relative.indexOf('\\') >= 0
            || relative.indexOf(':') >= 0 || relative.indexOf('\0') >= 0) {
            throw unavailable("底图本地路径无效");
        }
        for (String part : relative.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) { throw unavailable("底图本地路径无效"); }
        }
        Path root = Path.of(environment.getRequiredProperty("halo.work-dir")).resolve("attachments")
            .toAbsolutePath().normalize();
        Path path = root.resolve(relative).normalize();
        if (!path.startsWith(root)) { throw unavailable("底图本地路径越界"); }
        Path current = path.getRoot();
        for (Path part : path) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) { throw unavailable("底图路径不能包含符号链接"); }
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) { throw unavailable("底图文件不存在或不是普通文件"); }
        byte[] bytes;
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(MAX_SOURCE_BYTES + 1);
        }
        if (bytes.length > MAX_SOURCE_BYTES) { throw InputText.invalid("底图文件超过 20 MiB 内部读取上限"); }
        return decode(bytes);
    }

    static BufferedImage decode(byte[] bytes) throws IOException {
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) { throw InputText.invalid("底图文件无法解析为图片"); }
            var reader = readers.next();
            try {
                String format = reader.getFormatName().toLowerCase(Locale.ROOT);
                if (!format.equals("png") && !format.equals("jpeg") && !format.equals("jpg")) {
                    throw InputText.invalid("电子卡底图只支持 PNG 或 JPEG 图片");
                }
                reader.setInput(input, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width < 1 || height < 1 || width > EqslPngRenderer.MAX_DIMENSION
                    || height > EqslPngRenderer.MAX_DIMENSION || (long) width * height > EqslPngRenderer.MAX_PIXELS) {
                    throw InputText.invalid("底图尺寸超过 4096 像素或总像素上限");
                }
                return reader.read(0);
            } finally { reader.dispose(); }
        } catch (IOException error) {
            throw InputText.invalid("底图内容无法完整解码为 PNG 或 JPEG 图片");
        }
    }

    private static boolean samePath(String permalink, String saved) {
        try { return saved.equals(URI.create(permalink).getRawPath()); }
        catch (IllegalArgumentException error) { return false; }
    }

    private static ResponseStatusException unavailable(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
