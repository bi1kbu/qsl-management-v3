package com.bi1kbu.qsl.application;

import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.theme.ReactivePostContentHandler;

@Component
public class ApplicationPostContentHandler implements ReactivePostContentHandler {
    private final ApplicationEmbedTransformer embeds;
    public ApplicationPostContentHandler(ApplicationEmbedTransformer embeds) { this.embeds = embeds; }

    @Override
    public Mono<PostContentContext> handle(@NonNull PostContentContext value) {
        return Mono.just(PostContentContext.builder().post(value.getPost()).raw(value.getRaw())
            .rawType(value.getRawType()).content(embeds.transform(value.getContent())).build());
    }
}
