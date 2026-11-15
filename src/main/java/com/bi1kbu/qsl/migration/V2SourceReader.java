package com.bi1kbu.qsl.migration;

import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.SchemeManager;
import run.halo.app.extension.Unstructured;

/** Read-only source traversal; the caller owns maintenance, registration readiness and consistency. */
public final class V2SourceReader {
    private final ReactiveExtensionClient client;
    private final SchemeManager schemes;

    public V2SourceReader(ReactiveExtensionClient client, SchemeManager schemes) {
        this.client = client;
        this.schemes = schemes;
    }

    public Flux<SourceName> names() {
        return Flux.fromIterable(V2SourceCatalog.entries())
            .concatMap(entry -> names(entry).map(name -> new SourceName(entry.kind(), name)), 1);
    }

    public Flux<Unstructured> readAll() {
        return names().concatMap(source -> {
            var entry = V2SourceCatalog.byKind(source.kind());
            requireRegistered(entry);
            return client.fetch(entry.gvk(), source.name())
                .switchIfEmpty(Mono.error(new IllegalStateException(
                    "2.3.35 source disappeared after enumeration: " + source.kind() + "/" + source.name())));
        }, 1);
    }

    public Flux<SourceCount> counts() {
        return Flux.fromIterable(V2SourceCatalog.entries())
            .concatMap(entry -> names(entry).count().map(count -> new SourceCount(entry.kind(), count)), 1);
    }

    private Flux<String> names(V2SourceCatalog.SourceType entry) {
        return Flux.defer(() -> {
            requireRegistered(entry);
            return client.listAllNames(entry.type(), ListOptions.builder().build(), Sort.by("metadata.name"));
        });
    }

    private void requireRegistered(V2SourceCatalog.SourceType entry) {
        var scheme = schemes.get(entry.gvk());
        if (scheme.type() != entry.type()) {
            throw new IllegalStateException("2.3.35 source Scheme has another type: " + entry.kind());
        }
    }

    public record SourceName(String kind, String name) { }
    public record SourceCount(String kind, long count) { }
}
