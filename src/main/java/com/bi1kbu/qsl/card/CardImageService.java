package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.net.URI;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class CardImageService {
    private final ReactiveExtensionClient client;

    public CardImageService(ReactiveExtensionClient client) {
        this.client = client;
    }

    public Mono<CardImage> select(Actor actor, String attachmentName) {
        return client.fetch(Attachment.class, attachmentName)
            .filter(attachment -> attachment.getMetadata().getDeletionTimestamp() == null
                && attachment.getSpec() != null
                && actor.username().equals(attachment.getSpec().getOwnerName()))
            .switchIfEmpty(Mono.error(InputText.invalid("请选择本人附件中的有效图片")))
            .map(attachment -> {
                String path = imagePath(attachment);
                if (path == null) {
                    throw InputText.invalid("附件须为图片，且具有可用的访问路径");
                }
                return new CardImage(attachmentName, path);
            });
    }

    public Mono<ImageView> view(CardImage image) {
        if (image == null) {
            return Mono.empty();
        }
        return client.fetch(Attachment.class, image.attachmentName()).map(attachment -> {
            if (attachment.getMetadata().getDeletionTimestamp() != null) {
                return unavailable(image, "原图片附件已删除");
            }
            String path = imagePath(attachment);
            if (path == null) {
                return unavailable(image, "原图片附件的访问地址暂不可用");
            }
            if (!image.path().equals(path)) {
                return unavailable(image, "原图片附件的路径已改变，无法展示保存时的图片");
            }
            return new ImageView(image.attachmentName(), image.path(),
                attachment.getStatus().getPermalink(), null);
        }).defaultIfEmpty(unavailable(image, "原图片附件不存在"));
    }

    private static ImageView unavailable(CardImage image, String reason) {
        return new ImageView(image.attachmentName(), image.path(), null, reason);
    }

    private static String imagePath(Attachment attachment) {
        if (attachment.getSpec() == null || attachment.getSpec().getMediaType() == null
            || attachment.getStatus() == null || attachment.getStatus().getPermalink() == null) {
            return null;
        }
        try {
            if (!"image".equalsIgnoreCase(MediaType.parseMediaType(attachment.getSpec().getMediaType()).getType())) {
                return null;
            }
            URI uri = URI.create(attachment.getStatus().getPermalink());
            String scheme = uri.getScheme();
            boolean publicUrl = ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))
                && uri.getHost() != null && uri.getRawUserInfo() == null;
            boolean localPath = scheme == null && uri.getRawAuthority() == null;
            String path = uri.getRawPath();
            return (publicUrl || localPath) && path != null && path.startsWith("/")
                && path.length() > 1 && !path.startsWith("//") ? path : null;
        } catch (IllegalArgumentException invalidMetadata) {
            // Malformed host attachment metadata is unavailable, not a substitute image.
            return null;
        }
    }

    /** 同一张图兼作显示和打印时只读取一次，两个空位仍按原顺序保留。 */
    record Views(ImageView first, ImageView second) {
        static Mono<Views> load(CardImageService images, CardImage first, CardImage second) {
            return Mono.justOrEmpty(first).flatMap(images::view).singleOptional().flatMap(a -> {
                var view = a.orElse(null);
                if (java.util.Objects.equals(first, second)) { return Mono.just(new Views(view, view)); }
                return Mono.justOrEmpty(second).flatMap(images::view).singleOptional()
                    .map(b -> new Views(view, b.orElse(null)));
            });
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ImageView(String attachmentName, String path, String url, String unavailableReason) {
    }
}
