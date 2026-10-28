package com.bi1kbu.qsl.received;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class ReceivedImages {
    private final ReactiveExtensionClient client;
    private final CardImageService images;

    public ReceivedImages(ReactiveExtensionClient client, CardImageService images) {
        this.client = client;
        this.images = images;
    }

    public static List<ReceivedModels.ImageInput> normalize(List<ReceivedModels.ImageInput> input) {
        if (input == null) { return List.of(); }
        var names = new HashSet<String>();
        var result = new ArrayList<ReceivedModels.ImageInput>();
        for (var value : input) {
            if (value == null || value.side() == null) {
                throw InputText.invalid("每张图片须指定正面、背面或其他用途");
            }
            String name = InputText.required(value.attachmentName(), "附件编号", 253);
            if (!names.add(name)) { throw InputText.invalid("同一实物的当前图片不能重复选择同一附件"); }
            result.add(new ReceivedModels.ImageInput(name, value.side(),
                InputText.optional(value.purpose(), "图片用途说明", 500)));
        }
        return List.copyOf(result);
    }

    /** Called inside ReceivedOperations, also held by the native attachment mutation guard. */
    public Mono<List<ReceivedImage>> select(Actor actor, List<ReceivedModels.ImageInput> input,
                                             List<ReceivedImage> current) {
        return Flux.fromIterable(input).concatMap(selected -> {
            var retained = current.stream()
                .filter(image -> image.attachmentName().equals(selected.attachmentName())).findFirst();
            if (retained.isPresent()) {
                var image = retained.get();
                // Collaborators may retain the saved file, even if its uploader or current name changes.
                return Mono.just(new ReceivedImage(image.attachmentName(), image.path(), image.fileName(),
                    selected.side(), selected.purpose()));
            }
            return images.select(actor, selected.attachmentName()).flatMap(image ->
                client.fetch(Attachment.class, image.attachmentName())
                    .switchIfEmpty(Mono.error(InputText.invalid("图片附件在选入时已不可用，请重新选择")))
                    .map(attachment -> new ReceivedImage(image.attachmentName(), image.path(),
                        InputText.required(attachment.getSpec().getDisplayName(), "Halo 附件文件名", 1024),
                        selected.side(), selected.purpose())));
        }).collectList();
    }

    public static List<ReceivedImage> history(List<ReceivedImage> oldCurrent,
                                               List<ReceivedImage> oldHistory,
                                               List<ReceivedImage> newCurrent) {
        var history = new LinkedHashSet<>(oldHistory);
        oldCurrent.stream().filter(image -> !newCurrent.contains(image)).forEach(history::add);
        return List.copyOf(history);
    }

    public Mono<List<ImageView>> view(List<ReceivedImage> references) {
        return Flux.fromIterable(references).concatMap(reference ->
            images.view(new CardImage(reference.attachmentName(), reference.path()))
                .map(image -> new ImageView(reference, image.url(), image.unavailableReason())))
            .collectList();
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ImageView(ReceivedImage reference, String url, String unavailableReason) { }
}
