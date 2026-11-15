package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardImage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.DateTimeException;
import java.time.Instant;
import run.halo.app.extension.Unstructured;

/** Converts a reviewed design without reading attachments, allocating stock or changing the source. */
public final class V2CardDesignConversion {
    private static final ObjectMapper JSON = new ObjectMapper();

    private V2CardDesignConversion() { }

    /** The caller resolves the current attachment path and verifies its file before confirming migration. */
    public record Target(String targetId, String callsignId, CardDesign.Usages usages, CardImage currentImage,
                         long occupiedCards, long reservedCards, Long countedBlankCards) { }
    public record Result(CardDesign design, V2StockReconciliation.Result stock) { }

    public static CardDesign.Usages proposedUsages(Unstructured source) {
        var raw = source(source);
        var active = raw.at("/status/active");
        if (!active.isMissingNode() && !active.isNull() && !active.isBoolean()) {
            throw invalid("/status/active", "INVALID_FIELD_TYPE");
        }
        // In 2.3.35 active means QSL-only on the public online page, not an enabled switch.
        return new CardDesign.Usages(true, !active.asBoolean(false), true);
    }

    public static Result convert(Unstructured source, Target target) {
        var raw = source(source);
        if (target == null) { throw invalid("/target", "TARGET_REQUIRED"); }
        requireTarget(target.targetId(), "targetId");
        requireTarget(target.callsignId(), "callsignId");
        if (target.usages() == null) { throw invalid("/target/usages", "REVIEW_REQUIRED"); }
        if (target.reservedCards() > 0 && !target.usages().any()) {
            throw invalid("/target/usages", "RESERVED_DESIGN_HAS_NO_USAGE");
        }
        String name = text(raw, "/spec/cardVersion", 128);
        if (name == null || name.strip().equals("不发卡")) {
            throw invalid("/spec/cardVersion", "PHYSICAL_DESIGN_REQUIRED");
        }
        // availableInventory is the old pre-deduction base; versionTotal is not usable stock.
        var stock = V2StockReconciliation.reconcile(integer(raw, "/spec/availableInventory"),
            target.occupiedCards(), target.reservedCards(), target.countedBlankCards());
        if (stock.problem() != null) {
            throw invalid("/target/stock", stock.problem().name());
        }
        var image = target.currentImage();
        String attachment = text(raw, "/spec/imageAttachmentName", 253);
        String permalink = text(raw, "/spec/imagePermalink", 10000);
        String thumbnail = text(raw, "/spec/imageThumbnailUrl", 10000);
        if (attachment == null) {
            if (image != null || permalink != null || thumbnail != null) {
                throw invalid("/spec/imageAttachmentName", "IMAGE_REFERENCE_UNRESOLVED");
            }
        } else if (image == null || !attachment.equals(image.attachmentName())
            || image.path() == null || image.path().isBlank()) {
            throw invalid("/target/currentImage", "IMAGE_REFERENCE_MISMATCH");
        }
        String sourceId = text(raw, "/metadata/name", 253);
        var design = new CardDesign();
        design.setMetadata(RequestIdentity.metadata(target.targetId()));
        design.setSpec(new CardDesign.Spec(target.callsignId(), name, target.usages(), null,
            true, false, 1L, stock.targetTotal(), null, creationTime(raw), null, null));
        design.setImage(image);
        design.retainCurrentImage();
        design.setBusinessRevision(RequestIdentity.digest("v2-card-design", target.callsignId(),
            target.targetId(), sourceId));
        // Source remarks, edition total and manual order stay in the migration reconciliation;
        // none is a substitute for a current version label, quantity or invented change history.
        return new Result(design, stock);
    }

    private static JsonNode source(Unstructured source) {
        if (source == null) { throw invalid("/", "SOURCE_REQUIRED"); }
        JsonNode raw = JSON.valueToTree(source.getData());
        if (!(V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION).equals(text(raw, "/apiVersion", 128))
            || !"StationCard".equals(text(raw, "/kind", 64))
            || text(raw, "/metadata/name", 253) == null) {
            throw invalid("/kind", "SOURCE_IDENTITY_MISMATCH");
        }
        if (!raw.at("/spec").isObject()) { throw invalid("/spec", "SOURCE_SPEC_REQUIRED"); }
        return raw;
    }

    private static Long integer(JsonNode raw, String path) {
        var value = raw.at(path);
        if (value.isMissingNode() || value.isNull()) { return null; }
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw invalid(path, "INVALID_INTEGER");
        }
        return value.longValue();
    }

    private static Instant creationTime(JsonNode raw) {
        String value = text(raw, "/metadata/creationTimestamp", 128);
        if (value == null) { return null; }
        try { return Instant.parse(value); }
        catch (DateTimeException error) { throw invalid("/metadata/creationTimestamp", "INVALID_CREATION_TIME"); }
    }

    private static String text(JsonNode raw, String path, int maxLength) {
        var value = raw.at(path);
        if (value.isMissingNode() || value.isNull()) { return null; }
        if (!value.isTextual()) { throw invalid(path, "INVALID_FIELD_TYPE"); }
        String text = value.textValue();
        if (text.length() > maxLength) { throw invalid(path, "FIELD_TOO_LONG"); }
        return text.isBlank() ? null : text;
    }

    private static void requireTarget(String value, String name) {
        if (value == null || value.isBlank() || value.length() > 253 || !value.equals(value.strip())) {
            throw invalid("/target/" + name, "INVALID_TARGET_IDENTITY");
        }
    }

    private static InvalidConversion invalid(String path, String code) { return new InvalidConversion(path, code); }

    public static final class InvalidConversion extends IllegalArgumentException {
        private final String path;
        private final String code;
        private InvalidConversion(String path, String code) {
            super("2.3.35 card design requires review: " + path + " (" + code + ")");
            this.path = path;
            this.code = code;
        }
        public String path() { return path; }
        public String code() { return code; }
    }
}
