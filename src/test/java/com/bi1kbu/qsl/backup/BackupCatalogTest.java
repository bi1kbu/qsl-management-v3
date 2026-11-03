package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.bulkfill.FillTask;
import com.bi1kbu.qsl.callsign.CallsignGrant;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import com.bi1kbu.qsl.importlog.ImportBatch;
import com.bi1kbu.qsl.received.ReceivedImage;
import com.bi1kbu.qsl.received.ReceivedItem;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import run.halo.app.extension.GVK;

class BackupCatalogTest {
    @TempDir java.nio.file.Path temp;

    @Test
    void kindsAreUniqueAndMatchHaloSchemes() {
        assertThat(BackupCatalog.types()).hasSize(22).doesNotHaveDuplicates();
        for (var type : BackupCatalog.types()) {
            String kind = BackupCatalog.kind(type);
            assertThat(type.getAnnotation(GVK.class).kind()).isEqualTo(kind);
            assertThat(BackupCatalog.byKind(kind)).isEqualTo(type);
        }
        assertThat(BackupCatalog.kind(FillTask.class)).isEqualTo("QsoFillTask");
        assertThat(BackupCatalog.byKind("QsoFillTask")).isEqualTo(FillTask.class);
        assertThatThrownBy(() -> BackupCatalog.byKind("FillTask")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupCatalog.byKind("BackupJob"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void gathersCurrentAndHistoricalAttachmentReferences() {
        var design = new CardDesign();
        design.setImage(new CardImage("current", "/a"));
        design.setRetainedImages(List.of(new CardImage("old", "/b"), new CardImage("current", "/a")));
        assertThat(BackupCatalog.collectAttachmentNames(design)).containsExactlyInAnyOrder("current", "old");
        var card = new Card();
        card.setImage(new CardImage("card", "/c"));
        assertThat(BackupCatalog.collectAttachmentNames(card)).containsExactly("card");
        var received = new ReceivedItem();
        received.setImages(List.of(new ReceivedImage("now", "/d", "d", ReceivedImage.Side.FRONT, null)));
        received.setImageHistory(List.of(new ReceivedImage("past", "/e", "e", ReceivedImage.Side.BACK, null)));
        assertThat(BackupCatalog.collectAttachmentNames(received)).containsExactlyInAnyOrder("now", "past");
        var task = new CardBuildTask();
        var original = new CardBuildTask.StockSnapshot(new CardBuildTask.DesignSnapshot(
            "design", "revision-1", "name", CardDesign.Purpose.QSL, 1, new CardImage("plan", "/p")), null);
        var adopted = new CardBuildTask.StockSnapshot(new CardBuildTask.DesignSnapshot(
            "design", "revision-2", "name", CardDesign.Purpose.QSL, 1, new CardImage("adopted", "/q")), null);
        task.setSpec(new CardBuildTask.Spec("id", "batch", CardBuildTask.Scope.SELECTED, null,
            "digest", List.of(), original, "creator", Instant.EPOCH, Instant.EPOCH));
        task.setAdoptedStock(adopted);
        assertThat(BackupCatalog.collectAttachmentNames(task)).containsExactlyInAnyOrder("plan", "adopted");
        var batch = new ImportBatch();
        batch.setSpec(new ImportBatch.Spec("i", "source", "sha", "file", "actor", Instant.EPOCH));
        assertThat(BackupCatalog.collectAttachmentNames(batch)).containsExactly("source");
    }

    @Test
    void accountReferencesAreLimitedToOwnerAndActiveGrantAndPreserveUnknownIdentity() {
        var instance = new CallsignInstance();
        instance.setSpec(new CallsignInstance.Spec("A", "owner", "activity", true, false,
            "creator", Instant.EPOCH, "editor", Instant.EPOCH, null, 0));
        assertThat(BackupCatalog.currentAccountBindings(instance))
            .containsExactly(new BackupCatalog.AccountBinding("owner", null));
        var grant = new CallsignGrant();
        grant.setSpec(grantSpec(true));
        assertThat(BackupCatalog.currentAccountBindings(grant))
            .containsExactly(new BackupCatalog.AccountBinding("user", Instant.EPOCH));
        grant.setSpec(grantSpec(false));
        assertThat(BackupCatalog.currentAccountBindings(grant)).isEmpty();
    }

    private static CallsignGrant.Spec grantSpec(boolean active) {
        return new CallsignGrant.Spec("id", "user", Instant.EPOCH, "role", active,
            CallsignGrant.Level.READ, CallsignGrant.Level.READ, CallsignGrant.Level.READ,
            "creator", Instant.EPOCH, "editor", Instant.EPOCH, 0);
    }
}
