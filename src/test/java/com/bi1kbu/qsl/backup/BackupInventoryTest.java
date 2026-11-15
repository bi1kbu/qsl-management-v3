package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import com.bi1kbu.qsl.importlog.ImportBatch;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ReactiveExtensionClient;

class BackupInventoryTest {
    @TempDir Path stage;
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final BackupFiles files = mock(BackupFiles.class);
    private final BackupInventory inventory = new BackupInventory(client, files);

    @Test
    void validatesEveryBusinessKindAndRejectsAnUnlistedFile() throws Exception {
        var records = new ArrayList<BackupManifest.RecordFile>();
        for (var type : BackupCatalog.types()) {
            Extension object = type.getDeclaredConstructor().newInstance();
            String kind = BackupCatalog.kind(type);
            object.setMetadata(RequestIdentity.metadata("sample"));
            if (object instanceof CardBuildTask task) {
                task.setSpec(new CardBuildTask.Spec("instance", "design", CardBuildTask.Scope.SELECTED,
                    null, "digest", List.of(), null, "actor", Instant.EPOCH, Instant.EPOCH));
            }
            if (object instanceof ImportBatch batch) {
                batch.setSpec(new ImportBatch.Spec("instance", "missing-original", "digest", "log.adi",
                    "actor", Instant.EPOCH));
            }
            String path = "data/" + kind + "/sample.json";
            Path target = stage.resolve(path);
            Files.createDirectories(target.getParent());
            BackupJson.write(target, object);
            records.add(new BackupManifest.RecordFile(kind, "sample", path, Files.size(target),
                BackupArchive.sha256(target)));
        }
        var missing = new BackupManifest.AttachmentFile("missing-original", null, null, null, null, null,
            0, null, "原件缺失");
        var manifest = new BackupManifest(BackupManifest.FORMAT, Instant.EPOCH, "2.23.2", records, List.of(missing));
        BackupJson.write(stage.resolve("manifest.json"), manifest);

        assertThat(inventory.validate(stage).records()).hasSize(28);
        Files.writeString(stage.resolve("unlisted.txt"), "unexpected");
        assertThatThrownBy(() -> inventory.validate(stage)).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("未列入清单");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {1, 2})
    void rejectsPreviousInventoryAndPurposeFormatsBeforeReadingTheirRecords(int format) throws Exception {
        var previous = new BackupManifest(format, Instant.EPOCH, "2.23.2",
            List.of(new BackupManifest.RecordFile("CardBatch", "previous", "data/CardBatch/previous.json", 0, "unused")),
            List.of());
        BackupJson.write(stage.resolve("manifest.json"), previous);

        assertThatThrownBy(() -> inventory.validate(stage))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("备份格式版本或清单无效");
    }

    @Test
    void migrationIgnoresItsOwnControlRecordsButRestoreStillRequiresAnEmptyTarget() {
        when(client.listAll(any(), any(), any())).thenReturn(Flux.empty());
        when(client.listAll(org.mockito.ArgumentMatchers.eq(com.bi1kbu.qsl.migration.V2MigrationJob.class), any(), any()))
            .thenReturn(Flux.just(new com.bi1kbu.qsl.migration.V2MigrationJob()));
        inventory.requireEmptyBusiness();
        assertThatThrownBy(inventory::requireEmpty).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("目标已有QSL业务数据");
    }

    @Test
    void refusesRestoreWhenAnyBusinessObjectAlreadyExists() {
        when(client.listAll(any(), any(), any())).thenReturn(Flux.empty());
        when(client.listAll(org.mockito.ArgumentMatchers.eq(com.bi1kbu.qsl.qso.Qso.class), any(), any()))
            .thenReturn(Flux.just(new com.bi1kbu.qsl.qso.Qso()));
        assertThatThrownBy(inventory::requireEmpty).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("目标已有QSL业务数据");
    }
}
