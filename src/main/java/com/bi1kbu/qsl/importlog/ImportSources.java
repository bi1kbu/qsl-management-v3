package com.bi1kbu.qsl.importlog;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.adif.AdifMapper;
import com.bi1kbu.qsl.adif.AdifRetainedValues;
import com.bi1kbu.qsl.qso.ImportOrigin;
import com.bi1kbu.qsl.qso.Qso;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Published M3-02 rows retain raw fields; reconstruct file-wide APP types without needing the attachment. */
@Component
public class ImportSources {
    private final ReactiveExtensionClient client;
    private final AdifMapper mapper = new AdifMapper();
    public ImportSources(ReactiveExtensionClient client) { this.client = client; }

    public Mono<List<AdifRetainedValues.Value>> values(ImportBatch batch, ImportEntry entry) {
        if (entry.getRetainedValues() != null) return Mono.just(entry.getRetainedValues());
        return reconstruct(batch, entry.getSpec().mapping().sourceFields(), entry.getSpec().mapping().definitions());
    }
    public Mono<List<AdifRetainedValues.Value>> values(Qso qso) {
        if (qso.getRetainedValues() != null) return Mono.just(qso.getRetainedValues());
        if (qso.getImportOrigin() == null) return Mono.just(List.of());
        var origin = qso.getImportOrigin();
        return client.get(ImportBatch.class, origin.batchId())
            .flatMap(batch -> reconstruct(batch, origin.fields(), origin.definitions()));
    }

    /** Export reads each legacy batch's type context once, without changing its stored sources. */
    public Mono<Map<String, List<AdifRetainedValues.Value>>> valuesAll(List<Qso> qsos) {
        return Mono.defer(() -> {
            var contexts = new LinkedHashMap<String, Mono<SourceContext>>();
            return Flux.fromIterable(qsos).concatMap(qso -> {
                Mono<List<AdifRetainedValues.Value>> values;
                if (qso.getRetainedValues() != null || qso.getImportOrigin() == null) {
                    values = values(qso);
                } else {
                    var origin = qso.getImportOrigin();
                    var context = contexts.computeIfAbsent(origin.batchId(), id ->
                        client.get(ImportBatch.class, id).flatMap(batch -> appTypes(batch)
                            .map(types -> new SourceContext(batch.getFormat().mappingFormat(), types))).cache());
                    values = context.map(source -> mapper.retainedValues(origin.fields(),
                        origin.definitions(), source.types(), source.format()));
                }
                return values.map(value -> Map.entry(qso.getMetadata().getName(), value));
            }).collectMap(Map.Entry::getKey, Map.Entry::getValue);
        });
    }

    private record SourceContext(com.bi1kbu.qsl.adif.AdifParser.Format format, Map<String, String> types) {}

    private Mono<List<AdifRetainedValues.Value>> reconstruct(ImportBatch batch,
            List<AdifDocument.Field> fields, List<AdifDocument.Definition> definitions) {
        return appTypes(batch).map(types -> mapper.retainedValues(fields, definitions, types, batch.getFormat().mappingFormat()));
    }

    private Mono<Map<String, String>> appTypes(ImportBatch batch) {
        return client.listAll(ImportEntry.class, ListOptions.builder()
            .andQuery(equal("batchId", batch.getMetadata().getName())).build(), Sort.by("number"))
            .collectList().map(entries -> {
                var types = new LinkedHashMap<String, String>();
                for (var field : batch.getHeaderFields()) {
                    String name = field.name().toUpperCase(Locale.ROOT);
                    if (name.startsWith("APP_")) types.putIfAbsent(name, field.type() == null ? "M" : field.type());
                }
                for (var entry : entries) for (var field : entry.getSpec().mapping().sourceFields()) {
                    String name = field.name().toUpperCase(Locale.ROOT);
                    if (name.startsWith("APP_")) types.putIfAbsent(name, field.type() == null ? "M" : field.type());
                }
                return types;
            });
    }
    public static ImportOrigin origin(ImportBatch batch, ImportEntry entry) {
        String software = batch.getHeaderFields().stream()
            .filter(field -> Set.of("PROGRAMID", "PROGRAMVERSION").contains(field.name().toUpperCase(Locale.ROOT)))
            .map(AdifDocument.Field::value).reduce((left, right) -> left + " " + right).orElse(null);
        return new ImportOrigin(batch.getMetadata().getName(), entry.getSpec().number(), batch.getSpec().sha256(),
            batch.getSpec().filename(), software, entry.getSpec().mapping().sourceFields(), entry.getSpec().mapping().definitions());
    }
}
