package com.bi1kbu.qsl.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Optional;
import run.halo.app.extension.Unstructured;

/** Recognizes the old non-physical QSO choices; callers retain the source only for reconciliation. */
public final class V2CardSuppression {
    private static final ObjectMapper JSON = new ObjectMapper();

    private V2CardSuppression() { }

    public enum Reason { NO_SEND, NO_CARD }
    public record Suppression(String sourceCardId, String sourceQsoId, Reason reason) { }

    public static Optional<Suppression> inspect(Unstructured source) {
        JsonNode raw = JSON.valueToTree(source.getData());
        if (!(V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION).equals(text(raw, "/apiVersion"))
            || !"CardRecord".equals(text(raw, "/kind")) || text(raw, "/metadata/name") == null) {
            throw invalid("SOURCE_IDENTITY_MISMATCH");
        }
        var versions = V2ApplicationInspection.versions(text(raw, "/spec/cardVersion"));
        boolean noSend = versions.contains("不发卡");
        boolean noCard = versions.isEmpty() && text(raw, "/spec/cardDate") == null
            && text(raw, "/spec/cardTime") == null && "不创建卡片".equals(text(raw, "/spec/businessRemarks"));
        if (!noSend && !noCard) { return Optional.empty(); }
        if (noSend && versions.size() != 1) { throw invalid("MIXED_PHYSICAL_AND_NO_SEND"); }
        String qso = text(raw, "/spec/qsoRecordName");
        String type = text(raw, "/spec/cardType");
        String scene = text(raw, "/spec/sceneType");
        if (qso == null || (type != null && !type.equals("QSO")) || (scene != null && !scene.equals("QSO"))) {
            throw invalid("QSO_SUPPRESSION_REFERENCE_UNRESOLVED");
        }
        return Optional.of(new Suppression(text(raw, "/metadata/name"), qso, noSend ? Reason.NO_SEND : Reason.NO_CARD));
    }

    private static String text(JsonNode raw, String path) {
        var value = raw.at(path);
        if (value.isMissingNode() || value.isNull()) { return null; }
        if (!value.isTextual()) { throw invalid("INVALID_FIELD_TYPE:" + path); }
        return value.textValue().isBlank() ? null : value.textValue().trim();
    }

    private static IllegalArgumentException invalid(String code) {
        return new IllegalArgumentException("2.3.35 non-physical card requires review: " + code);
    }
}
