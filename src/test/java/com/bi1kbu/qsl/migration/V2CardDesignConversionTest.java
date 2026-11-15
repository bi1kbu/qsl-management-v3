package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.migration.V2CardDesignConversion.InvalidConversion;
import com.bi1kbu.qsl.migration.V2CardDesignConversion.Target;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import run.halo.app.extension.Unstructured;

class V2CardDesignConversionTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final CardDesign.Usages ALL = new CardDesign.Usages(true, true, true);

    @Test
    void oldPublicQslOnlyFlagDoesNotDisableTheDesignOrOfflineEyeballUse() {
        var source = source(Map.of("cardVersion", "卡款甲", "availableInventory", 100));
        source.getData().put("status", Map.of("active", true));
        var proposed = V2CardDesignConversion.proposedUsages(source);
        assertThat(proposed).isEqualTo(new CardDesign.Usages(true, false, true));
        assertThat(convert(source, proposed, null, 30, 10, null).design().getSpec().isEnabled()).isTrue();
        source.getData().put("status", Map.of("active", false));
        assertThat(V2CardDesignConversion.proposedUsages(source)).isEqualTo(ALL);
        source.getData().remove("status");
        assertThat(V2CardDesignConversion.proposedUsages(source)).isEqualTo(ALL);
    }

    @Test
    void keepsReviewedUsagesIncludingAllOffAndUsesBaseRatherThanEditionTotal() {
        var usages = new CardDesign.Usages(false, false, false);
        var result = convert(source(Map.of("cardVersion", "卡款甲", "availableInventory", 100,
            "versionTotal", 1000)), usages, null, 30, 0, null);
        assertThat(result.design().getSpec().usages()).isEqualTo(usages);
        assertThat(result.design().getSpec().totalQuantity()).isEqualTo(100);
        assertThat(result.stock().availableCards()).isEqualTo(70);
        assertThat(result.design().getSpec().effectiveQsoCapacity()).isEqualTo(1);
        assertThat(result.design().getSpec().designVersion()).isNull();
    }

    @Test
    void explicitBlankCountCorrectsDeficitWithoutAddingReservationsTwice() {
        var result = convert(source(Map.of("cardVersion", "甲", "availableInventory", 153)),
            ALL, null, 175, 10, 40L);
        assertThat(result.design().getSpec().totalQuantity()).isEqualTo(215);
        assertThat(result.stock().availableCards()).isEqualTo(30);
        assertThat(result.stock().basis()).isEqualTo(V2StockReconciliation.Basis.COUNTED_BLANK_CARDS);
        assertThat(result.stock().sourceBase()).isEqualTo(153);
    }

    @Test
    void reservedApplicationsCannotLoseAllEligibleUsages() {
        assertProblem(() -> convert(source(Map.of("cardVersion", "甲", "availableInventory", 10)),
            new CardDesign.Usages(false, false, false), null, 0, 1, null), "RESERVED_DESIGN_HAS_NO_USAGE");
    }

    @Test
    void raisesKnownSourceBaseToConsumptionButDoesNotGuessMissingStockOrReservations() {
        var source = source(Map.of("cardVersion", "甲", "availableInventory", 153));
        var result = convert(source, ALL, null, 175, 0, null);
        assertThat(result.design().getSpec().totalQuantity()).isEqualTo(175);
        assertThat(result.stock().sourceBase()).isEqualTo(153);
        assertThat(result.stock().blankCards()).isZero();
        assertThat(result.stock().availableCards()).isZero();
        assertThat(result.stock().basis()).isEqualTo(V2StockReconciliation.Basis.RAISED_TO_OCCUPIED);
        assertProblem(() -> convert(source, ALL, null, 175, 1, null), "RESERVATIONS_EXCEED_BLANK_CARDS");
        assertProblem(() -> convert(source, ALL, null, 175, 10, 9L), "RESERVATIONS_EXCEED_BLANK_CARDS");
        assertProblem(() -> convert(source(Map.of("cardVersion", "甲", "availableInventory", -1)),
            ALL, null, 0, 0, null), "PHYSICAL_COUNT_REQUIRED");
        assertProblem(() -> convert(source(Map.of("cardVersion", "甲", "versionTotal", 1000)),
            ALL, null, 0, 0, null), "PHYSICAL_COUNT_REQUIRED");
    }

    @Test
    void retainsCurrentImageAndKnownCreationTimeWithoutInventingHistoricalActors() {
        var source = source(Map.of("cardVersion", " 中文卡款 ", "availableInventory", 100,
            "imageAttachmentName", "image-one", "imagePermalink", "https://old.example/image.png",
            "remarks", "原备注"));
        source.getData().put("metadata", Map.of("name", "old-design",
            "creationTimestamp", "2026-01-01T12:00:00+08:00"));
        JsonNode before = JSON.valueToTree(source.getData());
        var image = new CardImage("image-one", "/upload/image.png");
        var design = convert(source, ALL, image, 30, 0, null).design();
        assertThat(design.getImage()).isEqualTo(image);
        assertThat(design.imagesForRetention()).containsExactly(image);
        assertThat(design.getSpec().name()).isEqualTo(" 中文卡款 ");
        assertThat(design.getSpec().createdAt()).isEqualTo(Instant.parse("2026-01-01T04:00:00Z"));
        assertThat(design.getSpec().createdBy()).isNull();
        assertThat(design.getSpec().updatedBy()).isNull();
        assertThat(design.getSpec().updatedAt()).isNull();
        assertThat(design.getPendingAudit()).isNull();
        assertThat(design.getMetadata().getVersion()).isNull();
        assertThat(design.getMetadata().getCreationTimestamp()).isNull();
        assertThat(design.getBusinessRevision()).isNotBlank();
        assertThat(JSON.<JsonNode>valueToTree(source.getData())).isEqualTo(before);
    }

    @Test
    void cannotSilentlyLoseOrReplaceAnExistingImageReference() {
        var source = source(Map.of("cardVersion", "甲", "availableInventory", 1,
            "imageAttachmentName", "image-one"));
        assertProblem(() -> convert(source, ALL, null, 0, 0, null), "IMAGE_REFERENCE_MISMATCH");
        assertProblem(() -> convert(source, ALL, new CardImage("image-two", "/upload/other.png"),
            0, 0, null), "IMAGE_REFERENCE_MISMATCH");
        assertProblem(() -> convert(source, ALL, new CardImage("image-one", " "),
            0, 0, null), "IMAGE_REFERENCE_MISMATCH");
        assertProblem(() -> convert(source(Map.of("cardVersion", "甲", "availableInventory", 1,
            "imagePermalink", "https://old.example/image.png")), ALL, null, 0, 0, null),
            "IMAGE_REFERENCE_UNRESOLVED");
        assertProblem(() -> convert(source(Map.of("cardVersion", "甲", "availableInventory", 1,
            "imageThumbnailUrl", "/upload/thumbnail.png")), ALL, null, 0, 0, null),
            "IMAGE_REFERENCE_UNRESOLVED");
    }

    @Test
    void noImageAndNoHistoricalTimestampRemainAbsent() {
        var design = convert(source(Map.of("cardVersion", "甲", "availableInventory", 0)),
            ALL, null, 0, 0, null).design();
        assertThat(design.getImage()).isNull();
        assertThat(design.imagesForRetention()).isEmpty();
        assertThat(design.getSpec().createdAt()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "不发卡"})
    void nonPhysicalNamesCannotProduceInventory(String name) {
        assertProblem(() -> convert(source(Map.of("cardVersion", name, "availableInventory", 1)),
            ALL, null, 0, 0, null), "PHYSICAL_DESIGN_REQUIRED");
    }

    @Test
    void invalidSourcesAndUnreviewedInputsDoNotProduceTargetObjects() {
        var source = source(Map.of("cardVersion", "甲", "availableInventory", 1));
        assertProblem(() -> convert(source, null, null, 0, 0, null), "REVIEW_REQUIRED");
        source.getData().put("kind", "CardRecord");
        assertProblem(() -> convert(source, ALL, null, 0, 0, null), "SOURCE_IDENTITY_MISMATCH");
        assertProblem(() -> convert(source(Map.of("cardVersion", "甲", "availableInventory", "100")),
            ALL, null, 0, 0, null), "INVALID_INTEGER");
        assertProblem(() -> convert(source(Map.of("cardVersion", "甲", "availableInventory", new BigDecimal("1.5"))),
            ALL, null, 0, 0, null), "INVALID_INTEGER");
        var wrongFlag = source(Map.of("cardVersion", "甲", "availableInventory", 1));
        wrongFlag.getData().put("status", Map.of("active", "true"));
        assertProblem(() -> V2CardDesignConversion.proposedUsages(wrongFlag), "INVALID_FIELD_TYPE");
    }

    private static V2CardDesignConversion.Result convert(Unstructured source, CardDesign.Usages usages,
                                                        CardImage image, long occupied, long reserved, Long blanks) {
        return V2CardDesignConversion.convert(source, new Target("target-design", "instance", usages,
            image, occupied, reserved, blanks));
    }

    private static void assertProblem(Runnable call, String code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(InvalidConversion.class, error ->
            assertThat(error.code()).isEqualTo(code));
    }

    private static Unstructured source(Map<String, ?> spec) {
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        data.put("kind", "StationCard");
        data.put("metadata", Map.of("name", "old-design"));
        data.put("spec", new LinkedHashMap<>(spec));
        return new Unstructured(data);
    }
}
