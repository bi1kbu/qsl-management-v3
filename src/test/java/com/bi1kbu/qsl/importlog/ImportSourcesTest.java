package com.bi1kbu.qsl.importlog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.adif.AdifMapper;
import com.bi1kbu.qsl.adif.AdifParser;
import com.bi1kbu.qsl.adif.AdifRetainedValues;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.qso.ImportOrigin;
import com.bi1kbu.qsl.qso.Qso;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

class ImportSourcesTest {
    private static final String BATCH_ID = "legacy-batch";

    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final ImportSources sources = new ImportSources(client);

    @Test
    void currentRetainedValuesAreReturnedWithoutLoadingBatch() {
        var retained = List.of(value("APP_VENDOR_NOTE", "kept", "M"));
        Qso qso = qso("qso-current", null);
        qso.setRetainedValues(retained);

        var result = sources.valuesAll(List.of(qso)).block();

        assertThat(result).containsEntry("qso-current", retained);
        assertThat(qso.getRetainedValues()).isEqualTo(retained);
        verifyNoInteractions(client);
    }

    @Test
    void legacyQsosReconstructAppTypesOnceFromFirstTypedBatchEntryWithoutChangingSources() {
        var firstQsoFields = List.of(field("APP_VENDOR_SCORE", "12", null));
        var secondQsoFields = List.of(field("APP_VENDOR_SCORE", "17", null));
        Qso firstQso = qso("qso-first", origin(firstQsoFields));
        Qso secondQso = qso("qso-second", origin(secondQsoFields));

        ImportBatch batch = new ImportBatch();
        batch.setMetadata(RequestIdentity.metadata(BATCH_ID));
        batch.setFormat(AdifParser.Format.ADI);
        ImportEntry firstEntry = entry(1, List.of(field("APP_VENDOR_SCORE", "12", "N")));
        ImportEntry secondEntry = entry(2, List.of(field("APP_VENDOR_SCORE", "17", null)));
        when(client.get(ImportBatch.class, BATCH_ID)).thenReturn(Mono.just(batch));
        when(client.listAll(eq(ImportEntry.class), any(ListOptions.class), any(Sort.class)))
                .thenReturn(Flux.just(firstEntry, secondEntry));

        var result = sources.valuesAll(List.of(firstQso, secondQso)).block();

        assertThat(result).containsOnlyKeys("qso-first", "qso-second");
        assertThat(result.get("qso-first")).extracting(AdifRetainedValues.Value::effectiveType)
                .containsExactly("N");
        assertThat(result.get("qso-second")).extracting(AdifRetainedValues.Value::effectiveType)
                .containsExactly("N");
        assertThat(firstQso.getImportOrigin().fields()).isEqualTo(firstQsoFields)
                .extracting(AdifDocument.Field::type).containsExactly((String) null);
        assertThat(secondQso.getImportOrigin().fields()).isEqualTo(secondQsoFields)
                .extracting(AdifDocument.Field::type).containsExactly((String) null);
        assertThat(firstEntry.getSpec().mapping().sourceFields()).extracting(AdifDocument.Field::type)
                .containsExactly("N");
        assertThat(secondEntry.getSpec().mapping().sourceFields()).extracting(AdifDocument.Field::type)
                .containsExactly((String) null);
        verify(client, times(1)).get(ImportBatch.class, BATCH_ID);
        verify(client, times(1)).listAll(eq(ImportEntry.class), any(ListOptions.class), any(Sort.class));
    }

    @Test
    void batchLookupFailurePropagatesInsteadOfDroppingLegacyQso() {
        var origin = origin(List.of(field("APP_VENDOR_NOTE", "source", null)));
        Qso qso = qso("qso-legacy", origin);
        var failure = new IllegalStateException("batch store unavailable");
        when(client.get(ImportBatch.class, BATCH_ID)).thenReturn(Mono.error(failure));

        assertThatThrownBy(() -> sources.valuesAll(List.of(qso)).block())
                .isSameAs(failure);
    }

    private static Qso qso(String id, ImportOrigin origin) {
        Qso qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata(id));
        qso.setImportOrigin(origin);
        return qso;
    }

    private static ImportOrigin origin(List<AdifDocument.Field> fields) {
        return new ImportOrigin(BATCH_ID, 1, "a".repeat(64), "legacy.adi", null, fields, List.of());
    }

    private static ImportEntry entry(int number, List<AdifDocument.Field> fields) {
        var mapping = new AdifMapper.Mapping(null, List.of(), List.of(), fields, List.of());
        var entry = new ImportEntry();
        entry.setMetadata(RequestIdentity.metadata("entry-" + number));
        entry.setSpec(new ImportEntry.Spec(BATCH_ID, "instance-a", number, mapping));
        return entry;
    }

    private static AdifDocument.Field field(String name, String value, String type) {
        return new AdifDocument.Field(name, value, type, Map.of());
    }

    private static AdifRetainedValues.Value value(String name, String value, String type) {
        return new AdifRetainedValues.Value(field(name, value, type), null, type);
    }
}
