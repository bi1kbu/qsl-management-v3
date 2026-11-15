package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.SchemeManager;
import run.halo.app.extension.Unstructured;

class V2SourceReaderTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final SchemeManager schemes = mock(SchemeManager.class);
    private final V2SourceReader reader = new V2SourceReader(client, schemes);

    @BeforeEach
    void registerSourceIdentitiesAndEmptyListings() {
        when(schemes.get(any(GroupVersionKind.class))).thenAnswer(invocation -> {
            GroupVersionKind gvk = invocation.getArgument(0);
            return Scheme.buildFromType(V2SourceCatalog.byKind(gvk.kind()).type());
        });
        when(client.listAllNames(any(), any(), any())).thenReturn(Flux.empty());
    }

    @Test
    void readsOriginalObjectsByGvkInKindAndNameOrderWithoutSourceWrites() {
        var first = source("AddressBookEntry", "a");
        var second = source("AddressBookEntry", "z");
        var third = source("QsoRecord", "q");
        when(client.listAllNames(eq(V2SourceCatalog.AddressBookEntry.class), any(), any()))
            .thenReturn(Flux.just("a", "z"));
        when(client.listAllNames(eq(V2SourceCatalog.QsoRecord.class), any(), any()))
            .thenReturn(Flux.just("q"));
        var json = new ObjectMapper();
        var before = json.valueToTree(first.getData());
        var readOrder = new ArrayList<String>();
        when(client.fetch(any(GroupVersionKind.class), any())).thenAnswer(invocation -> {
            GroupVersionKind gvk = invocation.getArgument(0);
            String name = invocation.getArgument(1);
            readOrder.add(gvk.kind() + "/" + name);
            return Mono.just(Map.of("a", first, "z", second, "q", third).get(name));
        });

        var result = reader.readAll().collectList().block();

        assertThat(result).containsExactly(first, second, third);
        assertThat(result.getFirst()).isSameAs(first);
        var after = json.valueToTree(first.getData());
        assertThat(after).isEqualTo(before);
        assertThat(readOrder).containsExactly("AddressBookEntry/a", "AddressBookEntry/z", "QsoRecord/q");
        for (var entry : V2SourceCatalog.entries()) {
            verify(client).listAllNames(eq(entry.type()), any(), eq(Sort.by("metadata.name")));
        }
        verify(client, never()).fetch(any(Class.class), any());
        verify(client, never()).create(any());
        verify(client, never()).update(any());
        verify(client, never()).delete(any());
        verify(schemes, never()).register(any(Class.class));
        verify(schemes, never()).unregister(any());
    }

    @Test
    void countsNamesWithoutFetchingOrLosingEmptyKinds() {
        when(client.listAllNames(eq(V2SourceCatalog.CardRecord.class), any(), any()))
            .thenReturn(Flux.just("one", "two"));

        var result = reader.counts().collectList().block();

        assertThat(result).hasSize(17);
        assertThat(result).extracting(V2SourceReader.SourceCount::kind)
            .containsExactlyElementsOf(V2SourceCatalog.entries().stream().map(V2SourceCatalog.SourceType::kind).toList());
        assertThat(result).filteredOn(value -> value.kind().equals("CardRecord"))
            .containsExactly(new V2SourceReader.SourceCount("CardRecord", 2));
        assertThat(result).filteredOn(value -> !value.kind().equals("CardRecord"))
            .allSatisfy(value -> assertThat(value.count()).isZero());
        verify(client, never()).fetch(any(GroupVersionKind.class), any());
    }

    @Test
    void disappearingListedObjectFailsInsteadOfBeingSkipped() {
        when(client.listAllNames(eq(V2SourceCatalog.CardRecord.class), any(), any()))
            .thenReturn(Flux.just("missing"));
        when(client.fetch(V2SourceCatalog.byKind("CardRecord").gvk(), "missing")).thenReturn(Mono.empty());

        assertThatThrownBy(() -> reader.readAll().collectList().block())
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("disappeared").hasMessageContaining("CardRecord/missing");
    }

    @Test
    void listAndCountFailuresArePropagatedInsteadOfReturningEmptyOrZero() {
        var failure = new IllegalStateException("source index unavailable");
        when(client.listAllNames(eq(V2SourceCatalog.AddressBookEntry.class), any(), any()))
            .thenReturn(Flux.error(failure));

        assertThatThrownBy(() -> reader.names().collectList().block()).isSameAs(failure);
        assertThatThrownBy(() -> reader.readAll().collectList().block()).isSameAs(failure);
        assertThatThrownBy(() -> reader.counts().collectList().block()).isSameAs(failure);
    }

    @Test
    void fetchFailuresArePropagatedWithoutAReplacementRecord() {
        when(client.listAllNames(eq(V2SourceCatalog.AddressBookEntry.class), any(), any()))
            .thenReturn(Flux.just("failed"));
        var failure = new IllegalStateException("source read failed");
        when(client.fetch(V2SourceCatalog.byKind("AddressBookEntry").gvk(), "failed"))
            .thenReturn(Mono.error(failure));

        assertThatThrownBy(() -> reader.readAll().collectList().block()).isSameAs(failure);
    }

    @Test
    void missingOrMismatchedSchemeCannotLookLikeAnEmptySource() {
        var first = V2SourceCatalog.entries().getFirst();
        var failure = new IllegalStateException("source Scheme not registered");
        when(schemes.get(first.gvk())).thenThrow(failure);

        assertThatThrownBy(() -> reader.names().collectList().block()).isSameAs(failure);
        assertThatThrownBy(() -> reader.counts().collectList().block()).isSameAs(failure);

        doReturn(Scheme.buildFromType(V2SourceCatalog.QsoRecord.class)).when(schemes).get(first.gvk());
        assertThatThrownBy(() -> reader.readAll().collectList().block())
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("another type");
        verify(client, never()).listAllNames(any(), any(), any());
    }

    @Test
    void cancellationDoesNotFetchRemainingObjects() {
        when(client.listAllNames(eq(V2SourceCatalog.AddressBookEntry.class), any(), any()))
            .thenReturn(Flux.just("one", "two"));
        var gvk = V2SourceCatalog.byKind("AddressBookEntry").gvk();
        when(client.fetch(gvk, "one")).thenReturn(Mono.just(source("AddressBookEntry", "one")));

        assertThat(reader.readAll().take(1).collectList().block()).hasSize(1);

        verify(client, never()).fetch(gvk, "two");
        verify(client, never()).listAllNames(eq(V2SourceCatalog.BureauEntry.class), any(), any());
    }

    private static Unstructured source(String kind, String name) {
        var spec = new LinkedHashMap<String, Object>();
        spec.put("text", " 中文原文,\"引号\"\r\n第二行 ");
        spec.put("unknown", null);
        spec.put("extensionFields", List.of(Map.of("newField", true), 7));
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        data.put("kind", kind);
        data.put("metadata", new LinkedHashMap<>(Map.of("name", name, "version", 42L,
            "annotations", Map.of("original", "保留"))));
        data.put("spec", spec);
        data.put("status", Map.of("futureStatus", List.of("unknown", "原值")));
        data.put("unknownTopLevel", Map.of("retained", "原文"));
        return new Unstructured(data);
    }
}
