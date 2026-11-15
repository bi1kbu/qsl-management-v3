package com.bi1kbu.qsl.application;

import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.theme.ReactiveSinglePageContentHandler;

@Component
public class ApplicationSinglePageContentHandler implements ReactiveSinglePageContentHandler {
    private final ApplicationEmbedTransformer embeds;
    public ApplicationSinglePageContentHandler(ApplicationEmbedTransformer embeds) { this.embeds = embeds; }

    @Override
    public Mono<SinglePageContentContext> handle(@NonNull SinglePageContentContext value) {
        return Mono.just(SinglePageContentContext.builder().singlePage(value.getSinglePage()).raw(value.getRaw())
            .rawType(value.getRawType()).content(embeds.transform(value.getContent())).build());
    }
}
