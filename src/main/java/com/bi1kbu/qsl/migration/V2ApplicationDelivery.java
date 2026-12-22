package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.application.CardApplication.Contact;
import com.bi1kbu.qsl.application.CardApplication.Delivery;
import com.bi1kbu.qsl.application.CardApplication.Route;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import run.halo.app.extension.Unstructured;

/** Resolves stored delivery evidence without searching by name, creating references or writing data. */
public final class V2ApplicationDelivery {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String API_VERSION = V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION;

    private V2ApplicationDelivery() { }

    /** Maps are indexed by exact old metadata.name; bureauIds contains already resolved formal target IDs. */
    public record Sources(Map<String, Unstructured> addressBooks, Map<String, Unstructured> bureaus,
                          Map<String, Unstructured> cards, Map<String, String> bureauIds) {
        @Override
        public String toString() { return "Sources[private source references]"; }
    }

    public static Delivery resolve(Unstructured application, Sources sources) {
        JsonNode raw = json(application, "/metadata/name");
        String kind = text(raw, "/kind");
        if (!Set.of("ExchangeRequest", "QslCardRequest").contains(orEmpty(kind))) {
            throw invalid(Code.INVALID_SOURCE_IDENTITY, "/kind");
        }
        validateIdentity(raw, kind, null, "/metadata/name");
        if (kind.equals("ExchangeRequest")) {
            var useBureau = raw.at("/spec/useBureau");
            if (useBureau.isMissingNode() || useBureau.isNull()) {
                throw invalid(Code.ROUTE_REQUIRED, "/spec/useBureau");
            }
            if (!useBureau.isBoolean()) {
                throw invalid(Code.INVALID_FIELD_TYPE, "/spec/useBureau");
            }
            return useBureau.booleanValue() ? exchangeBureau(raw, sources)
                : new Delivery(Route.DIRECT, contact(raw, false), null, null);
        }
        String route = text(raw, "/spec/addressType");
        if (route == null) { throw invalid(Code.ROUTE_REQUIRED, "/spec/addressType"); }
        if (!Set.of("PERSONAL", "BUREAU").contains(route)) {
            throw invalid(Code.UNSUPPORTED_ROUTE, "/spec/addressType");
        }
        String reference = reference(raw, "/spec/addressEntryName");
        if (route.equals("BUREAU")) {
            dependency(sources.bureaus(), reference, "BureauEntry", "/spec/addressEntryName");
            return bureau(reference, sources, "/spec/addressEntryName");
        }
        var address = dependency(sources.addressBooks(), reference, "AddressBookEntry", "/spec/addressEntryName");
        if (differentKnownCalls(raw, address)) {
            throw invalid(Code.ADDRESS_CALLSIGN_MISMATCH, "/spec/addressEntryName");
        }
        return new Delivery(Route.DIRECT, contact(address, true), null, null);
    }

    private static Delivery exchangeBureau(JsonNode application, Sources sources) {
        String cardName = text(application, "/status/createdCardRecordName");
        if (cardName == null || cardName.equals("历史已创建卡片")) {
            throw invalid(Code.EXCHANGE_CARD_REFERENCE_REQUIRED, "/status/createdCardRecordName");
        }
        var card = dependency(sources.cards(), cardName, "CardRecord", "/status/createdCardRecordName");
        String scene = text(card, "/spec/sceneType");
        String type = text(card, "/spec/cardType");
        var selected = V2ApplicationInspection.versions(text(application, "/spec/cardVersion"));
        var linked = V2ApplicationInspection.versions(text(card, "/spec/cardVersion"));
        if (differentKnownCalls(application, card)
            || (scene != null && !scene.equals("ONLINE_EYEBALL"))
            || (type != null && !type.equals("EYEBALL"))
            || (!selected.isEmpty() && !linked.isEmpty() && !selected.equals(linked))) {
            throw invalid(Code.EXCHANGE_CARD_MISMATCH, "/status/createdCardRecordName");
        }
        String reference = reference(card, "/spec/addressEntryName");
        var bureau = dependency(sources.bureaus(), reference, "BureauEntry", "/spec/addressEntryName");
        for (String field : new String[] {"bureauName", "address", "postalCode"}) {
            String path = "/spec/" + field;
            String declared = text(application, path);
            if (declared == null) { throw invalid(Code.BUREAU_DECLARATION_REQUIRED, path); }
            if (!declared.equals(text(bureau, path))) {
                throw invalid(Code.BUREAU_DECLARATION_MISMATCH, path);
            }
        }
        return bureau(reference, sources, "/spec/addressEntryName");
    }

    private static Delivery bureau(String sourceId, Sources sources, String path) {
        String targetId = sources.bureauIds().get(sourceId);
        if (targetId == null || targetId.isBlank()) {
            throw invalid(Code.TARGET_BUREAU_UNRESOLVED, path);
        }
        return new Delivery(Route.BUREAU, null, targetId, null);
    }

    private static Contact contact(JsonNode source, boolean addressBook) {
        return new Contact(text(source, "/spec/name"), null, text(source, "/spec/address"),
            addressBook ? text(source, "/spec/destinationCountry") : null,
            text(source, "/spec/postalCode"), text(source, "/spec/telephone"));
    }

    private static boolean differentKnownCalls(JsonNode application, JsonNode dependency) {
        String expected = text(application, "/spec/callSign");
        String actual = text(dependency, "/spec/callSign");
        return expected != null && actual != null
            && !expected.trim().toUpperCase(Locale.ROOT).equals(actual.trim().toUpperCase(Locale.ROOT));
    }

    private static String reference(JsonNode source, String path) {
        String value = text(source, path);
        if (value == null) { throw invalid(Code.ADDRESS_REFERENCE_REQUIRED, path); }
        return value;
    }

    private static JsonNode dependency(Map<String, Unstructured> values, String name, String kind, String path) {
        JsonNode raw = json(values.get(name), path);
        validateIdentity(raw, kind, name, path);
        return raw;
    }

    private static JsonNode json(Unstructured source, String path) {
        if (source == null) { throw invalid(Code.SOURCE_REFERENCE_MISSING, path); }
        return JSON.valueToTree(source.getData());
    }

    private static void validateIdentity(JsonNode raw, String kind, String expectedName, String path) {
        String name = text(raw, "/metadata/name");
        if (!API_VERSION.equals(text(raw, "/apiVersion")) || !kind.equals(text(raw, "/kind"))
            || name == null || (expectedName != null && !expectedName.equals(name))) {
            throw invalid(Code.INVALID_SOURCE_IDENTITY, path);
        }
        if (!raw.path("spec").isObject()) { throw invalid(Code.INVALID_FIELD_TYPE, "/spec"); }
    }

    private static String text(JsonNode raw, String path) {
        var value = raw.at(path);
        if (value.isNull() || value.isMissingNode()) { return null; }
        if (!value.isTextual()) { throw invalid(Code.INVALID_FIELD_TYPE, path); }
        return value.textValue().isBlank() ? null : value.textValue();
    }

    private static String orEmpty(String value) { return value == null ? "" : value; }
    private static InvalidDelivery invalid(Code code, String path) { return new InvalidDelivery(code, path); }

    public enum Code {
        INVALID_SOURCE_IDENTITY, INVALID_FIELD_TYPE, ROUTE_REQUIRED, UNSUPPORTED_ROUTE,
        ADDRESS_REFERENCE_REQUIRED, SOURCE_REFERENCE_MISSING, TARGET_BUREAU_UNRESOLVED,
        EXCHANGE_CARD_REFERENCE_REQUIRED, EXCHANGE_CARD_MISMATCH, ADDRESS_CALLSIGN_MISMATCH,
        BUREAU_DECLARATION_REQUIRED, BUREAU_DECLARATION_MISMATCH
    }

    public static final class InvalidDelivery extends IllegalArgumentException {
        private final Code code;
        private final String path;

        private InvalidDelivery(Code code, String path) {
            super("2.3.35 application delivery requires review: " + path + " (" + code + ")");
            this.code = code;
            this.path = path;
        }

        public Code code() { return code; }
        public String path() { return path; }
    }
}
