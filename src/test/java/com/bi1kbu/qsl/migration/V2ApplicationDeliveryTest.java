package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.application.CardApplication.Contact;
import com.bi1kbu.qsl.application.CardApplication.Route;
import com.bi1kbu.qsl.migration.V2ApplicationDelivery.Code;
import com.bi1kbu.qsl.migration.V2ApplicationDelivery.InvalidDelivery;
import com.bi1kbu.qsl.migration.V2ApplicationDelivery.Sources;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import run.halo.app.extension.Unstructured;
import run.halo.app.infra.utils.JsonUtils;

@SuppressWarnings({"removal", "deprecation"})
class V2ApplicationDeliveryTest {
    @Test
    void directExchangeCopiesStoredFieldsWithoutInventingCountryOrRecipient() {
        var application = exchange(false);
        spec(application).putAll(Map.of("name", " 合成收件人 ", "address", "合成地址第一行\n第二行",
            "postalCode", "000001", "telephone", "synthetic-phone"));
        var before = JsonUtils.objectToJson(application.getData());

        var delivery = V2ApplicationDelivery.resolve(application, emptySources());

        assertThat(delivery.route()).isEqualTo(Route.DIRECT);
        assertThat(delivery.contact()).isEqualTo(new Contact(" 合成收件人 ", null, "合成地址第一行\n第二行",
            null, "000001", "synthetic-phone"));
        assertThat(delivery.bureauId()).isNull();
        assertThat(delivery.proposedBureau()).isNull();
        assertThat(JsonUtils.objectToJson(application.getData())).isEqualTo(before);

        spec(application).remove("name");
        spec(application).remove("telephone");
        assertThat(V2ApplicationDelivery.resolve(application, emptySources()).contact())
            .isEqualTo(new Contact(null, null, "合成地址第一行\n第二行", null, "000001", null));
    }

    @Test
    void personalQslUsesOnlyExplicitAddressEntryAndPreservesHistoricalGaps() {
        var application = qsl("PERSONAL", "address-1");
        spec(application).put("address", "ignored-inline-address");
        var address = source("AddressBookEntry", "address-1", Map.of(
            "callSign", " bg0tst ", "address", "合成地址", "postalCode", "000002"));
        var sources = new Sources(Map.of("address-1", address), Map.of(), Map.of(), Map.of());
        var before = JsonUtils.objectToJson(address.getData());

        var delivery = V2ApplicationDelivery.resolve(application, sources);

        assertThat(delivery.route()).isEqualTo(Route.DIRECT);
        assertThat(delivery.contact()).isEqualTo(new Contact(null, null, "合成地址", null, "000002", null));
        assertThat(JsonUtils.objectToJson(address.getData())).isEqualTo(before);
    }

    @Test
    void personalQslPreservesStoredCountryAndAllowsAbsentAddress() {
        var address = source("AddressBookEntry", "address-1", Map.of("destinationCountry", "合成国家"));
        var sources = new Sources(Map.of("address-1", address), Map.of(), Map.of(), Map.of());

        var delivery = V2ApplicationDelivery.resolve(qsl("PERSONAL", "address-1"), sources);

        assertThat(delivery.contact()).isEqualTo(new Contact(null, null, null, "合成国家", null, null));
    }

    @Test
    void bureauQslUsesExplicitFormalMappingWithoutCreatingContactOrProposal() {
        var sources = new Sources(Map.of(), Map.of("bureau-1", bureau("bureau-1")),
            Map.of(), Map.of("bureau-1", "target-bureau"));

        var delivery = V2ApplicationDelivery.resolve(qsl("BUREAU", "bureau-1"), sources);

        assertThat(delivery.route()).isEqualTo(Route.BUREAU);
        assertThat(delivery.bureauId()).isEqualTo("target-bureau");
        assertThat(delivery.contact()).isNull();
        assertThat(delivery.proposedBureau()).isNull();
    }

    @Test
    void bureauExchangeFollowsCardReferenceDespiteAnotherBureauWithSameDeclaration() {
        var application = exchange(true);
        var first = bureau("bureau-1");
        var sameDeclaration = bureau("bureau-2");
        var sources = new Sources(Map.of(), Map.of("bureau-1", first, "bureau-2", sameDeclaration),
            Map.of("card-1", card()), Map.of("bureau-1", "target-1", "bureau-2", "target-2"));
        var before = JsonUtils.objectToJson(Map.of("application", application.getData(),
            "card", sources.cards().get("card-1").getData(), "bureau", first.getData()));

        var delivery = V2ApplicationDelivery.resolve(application, sources);

        assertThat(delivery.bureauId()).isEqualTo("target-1");
        assertThat(delivery.contact()).isNull();
        assertThat(JsonUtils.objectToJson(Map.of("application", application.getData(),
            "card", sources.cards().get("card-1").getData(), "bureau", first.getData()))).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "历史已创建卡片"})
    void bureauExchangeWithoutConcreteCardNeverGuessesByBureauName(String cardName) {
        var application = exchange(true);
        status(application).put("createdCardRecordName", cardName);

        expectInvalid(application, bureauSources(), Code.EXCHANGE_CARD_REFERENCE_REQUIRED,
            "/status/createdCardRecordName");
    }

    @Test
    void everyExplicitReferenceAndTargetMappingMustExist() {
        var application = exchange(true);
        var sources = bureauSources();
        expectInvalid(application, new Sources(Map.of(), sources.bureaus(), Map.of(), sources.bureauIds()),
            Code.SOURCE_REFERENCE_MISSING, "/status/createdCardRecordName");

        spec(sources.cards().get("card-1")).remove("addressEntryName");
        expectInvalid(application, sources, Code.ADDRESS_REFERENCE_REQUIRED, "/spec/addressEntryName");

        sources = bureauSources();
        expectInvalid(application, new Sources(Map.of(), Map.of(), sources.cards(), sources.bureauIds()),
            Code.SOURCE_REFERENCE_MISSING, "/spec/addressEntryName");
        expectInvalid(application, new Sources(Map.of(), sources.bureaus(), sources.cards(), Map.of()),
            Code.TARGET_BUREAU_UNRESOLVED, "/spec/addressEntryName");
        expectInvalid(qsl("PERSONAL", "missing-address"), emptySources(),
            Code.SOURCE_REFERENCE_MISSING, "/spec/addressEntryName");
        expectInvalid(qsl("BUREAU", "bureau-1"), emptySources(),
            Code.SOURCE_REFERENCE_MISSING, "/spec/addressEntryName");
    }

    @ParameterizedTest
    @ValueSource(strings = {"bureauName", "address", "postalCode"})
    void bureauExchangeRequiresEveryOriginalDeclarationToMatchExactly(String field) {
        var application = exchange(true);
        spec(application).put(field, spec(application).get(field) + " ");
        expectInvalid(application, bureauSources(), Code.BUREAU_DECLARATION_MISMATCH, "/spec/" + field);

        spec(application).remove(field);
        expectInvalid(application, bureauSources(), Code.BUREAU_DECLARATION_REQUIRED, "/spec/" + field);
    }

    @ParameterizedTest
    @ValueSource(strings = {"apiVersion", "kind", "metadata"})
    void rejectsWrongApplicationSourceIdentity(String field) {
        var application = exchange(false);
        application.getData().put(field, field.equals("metadata") ? Map.of("name", " ") : "wrong");
        expectInvalid(application, emptySources(), Code.INVALID_SOURCE_IDENTITY,
            field.equals("kind") ? "/kind" : "/metadata/name");
    }

    @ParameterizedTest
    @ValueSource(strings = {"apiVersion", "kind", "metadata"})
    void rejectsWrongReferencedSourceIdentity(String field) {
        var sources = bureauSources();
        sources.cards().get("card-1").getData().put(field,
            field.equals("metadata") ? Map.of("name", "different-card") : "wrong");
        expectInvalid(exchange(true), sources, Code.INVALID_SOURCE_IDENTITY, "/status/createdCardRecordName");

        sources = bureauSources();
        sources.bureaus().get("bureau-1").getData().put(field,
            field.equals("metadata") ? Map.of("name", "different-bureau") : "wrong");
        expectInvalid(qsl("BUREAU", "bureau-1"), sources,
            Code.INVALID_SOURCE_IDENTITY, "/spec/addressEntryName");

        var address = source("AddressBookEntry", "address-1", Map.of());
        address.getData().put(field, field.equals("metadata") ? Map.of("name", "different-address") : "wrong");
        expectInvalid(qsl("PERSONAL", "address-1"),
            new Sources(Map.of("address-1", address), Map.of(), Map.of(), Map.of()),
            Code.INVALID_SOURCE_IDENTITY, "/spec/addressEntryName");
    }

    @Test
    void missingOrUnknownRouteIsNeverInferredFromContactFields() {
        var application = exchange(false);
        spec(application).remove("useBureau");
        expectInvalid(application, emptySources(), Code.ROUTE_REQUIRED, "/spec/useBureau");
        spec(application).put("useBureau", "false");
        expectInvalid(application, emptySources(), Code.INVALID_FIELD_TYPE, "/spec/useBureau");

        application = qsl("", "address-1");
        expectInvalid(application, emptySources(), Code.ROUTE_REQUIRED, "/spec/addressType");
        spec(application).put("addressType", "DIRECT");
        expectInvalid(application, emptySources(), Code.UNSUPPORTED_ROUTE, "/spec/addressType");
        spec(application).put("addressType", "PERSONAL");
        spec(application).remove("addressEntryName");
        spec(application).put("address", "synthetic-inline-address");
        expectInvalid(application, emptySources(), Code.ADDRESS_REFERENCE_REQUIRED, "/spec/addressEntryName");
    }

    @Test
    void malformedContactIsNotCoercedIntoText() {
        var application = exchange(false);
        spec(application).put("telephone", 123);
        expectInvalid(application, emptySources(), Code.INVALID_FIELD_TYPE, "/spec/telephone");
    }

    @ParameterizedTest
    @ValueSource(strings = {"callSign", "sceneType", "cardType", "cardVersion"})
    void inconsistentLinkedCardCannotEstablishBureauIdentity(String field) {
        var sources = bureauSources();
        spec(sources.cards().get("card-1")).put(field, field.equals("cardVersion") ? "a，B" : "different");
        expectInvalid(exchange(true), sources, Code.EXCHANGE_CARD_MISMATCH, "/status/createdCardRecordName");
    }

    @Test
    void personalAddressKnownCallsignMustBelongToApplicant() {
        var address = source("AddressBookEntry", "address-1", Map.of("callSign", "BG0OTHER"));
        expectInvalid(qsl("PERSONAL", "address-1"),
            new Sources(Map.of("address-1", address), Map.of(), Map.of(), Map.of()),
            Code.ADDRESS_CALLSIGN_MISMATCH, "/spec/addressEntryName");
    }

    @Test
    void diagnosticsDoNotContainPrivateSourceValues() {
        var application = exchange(true);
        spec(application).put("address", "synthetic-private-address");
        var sources = bureauSources();

        assertThat(sources.toString()).isEqualTo("Sources[private source references]");
        assertThatThrownBy(() -> V2ApplicationDelivery.resolve(application, sources))
            .isInstanceOf(InvalidDelivery.class)
            .hasMessage("2.3.35 application delivery requires review: /spec/address (BUREAU_DECLARATION_MISMATCH)");
    }

    private static void expectInvalid(Unstructured application, Sources sources, Code code, String path) {
        assertThatThrownBy(() -> V2ApplicationDelivery.resolve(application, sources))
            .isInstanceOfSatisfying(InvalidDelivery.class, error -> {
                assertThat(error.code()).isEqualTo(code);
                assertThat(error.path()).isEqualTo(path);
            });
    }

    private static Sources emptySources() { return new Sources(Map.of(), Map.of(), Map.of(), Map.of()); }

    private static Sources bureauSources() {
        return new Sources(Map.of(), Map.of("bureau-1", bureau("bureau-1")),
            Map.of("card-1", card()), Map.of("bureau-1", "target-bureau"));
    }

    private static Unstructured exchange(boolean useBureau) {
        var application = source("ExchangeRequest", "exchange-1", Map.of("callSign", "BG0TST",
            "useBureau", useBureau, "cardVersion", "A，B", "bureauName", "合成 Bureau",
            "address", "合成 Bureau 地址", "postalCode", "000003"));
        application.getData().put("status", new LinkedHashMap<>(Map.of("createdCardRecordName", "card-1")));
        return application;
    }

    private static Unstructured qsl(String route, String reference) {
        return source("QslCardRequest", "qsl-1", Map.of("callSign", "BG0TST",
            "addressType", route, "addressEntryName", reference));
    }

    private static Unstructured bureau(String name) {
        return source("BureauEntry", name, Map.of("bureauName", "合成 Bureau",
            "address", "合成 Bureau 地址", "postalCode", "000003"));
    }

    private static Unstructured card() {
        return source("CardRecord", "card-1", Map.of("callSign", "bg0tst", "cardType", "EYEBALL",
            "sceneType", "ONLINE_EYEBALL", "cardVersion", "B; A;A", "addressEntryName", "bureau-1"));
    }

    private static Unstructured source(String kind, String name, Map<String, Object> spec) {
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        data.put("kind", kind);
        data.put("metadata", new LinkedHashMap<>(Map.of("name", name)));
        data.put("spec", new LinkedHashMap<>(spec));
        return new Unstructured(data);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> spec(Unstructured source) {
        return (Map<String, Object>) source.getData().get("spec");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> status(Unstructured source) {
        return (Map<String, Object>) source.getData().get("status");
    }
}
