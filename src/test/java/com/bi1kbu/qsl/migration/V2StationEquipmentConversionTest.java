package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.callsign.Activity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import run.halo.app.extension.Unstructured;

class V2StationEquipmentConversionTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void flattensCategoriesWithoutLosingOriginalCombinationsOrChoosingTheFirstDefault() throws Exception {
        var first = source("one", Map.of("rigName", " 设备A ", "antennas", List.of(" 天线甲 ", "天线乙"),
            "powers", List.of("005.00 W", " H "), "modes", List.of(" USB ", "FM"), "remarks", " 原备注\n第二行 "));
        first.getData().put("status", Map.of("enabled", false));
        var second = source("two", Map.of("rigName", "设备B", "antennas", List.of("天线甲", "天线丙"),
            "powers", List.of("5", "20瓦"), "modes", List.of("SSB")));
        var sources = List.of(first, second);
        JsonNode before = JSON.valueToTree(sources.stream().map(Unstructured::getData).toList());

        var result = V2StationEquipmentConversion.convert(sources);
        assertThat(result.candidates()).isEqualTo(new Activity.Candidates(List.of("设备A", "设备B"),
            List.of("天线甲", "天线乙", "天线丙"), List.of(), List.of("5", "20"), List.of(), List.of()));
        assertThat(result.effectiveDefaults()).isEqualTo(Activity.Defaults.empty());
        assertThat(result.reconciliation()).hasSize(2);
        var original = result.reconciliation().getFirst();
        assertThat(original.sourceId()).isEqualTo("one");
        assertThat(original.rigName()).isEqualTo(" 设备A ");
        assertThat(original.antennas()).containsExactly(" 天线甲 ", "天线乙");
        assertThat(original.powers()).containsExactly(
            new V2StationEquipmentConversion.PowerReview("005.00 W", "5", V2StationEquipmentConversion.PowerDisposition.WATTS),
            new V2StationEquipmentConversion.PowerReview(" H ", null, V2StationEquipmentConversion.PowerDisposition.UNCONVERTED));
        assertThat(original.modes()).containsExactly(" USB ", "FM");
        assertThat(original.remarks()).isEqualTo(" 原备注\n第二行 ");
        assertThat(original.enabled()).isFalse();
        assertThat(result.reconciliation().get(1).modes()).containsExactly("SSB");
        assertThat(JSON.<JsonNode>valueToTree(sources.stream().map(Unstructured::getData).toList())).isEqualTo(before);
        assertThat(JSON.readValue(JSON.writeValueAsBytes(result), V2StationEquipmentConversion.Result.class)).isEqualTo(result);
    }

    @Test
    void deduplicatesUsingCurrentActivityIdentityAndDerivesOnlySoleCandidateDefaults() {
        var sources = List.of(source("one", Map.of("rigName", " Rig ", "antennas", List.of("ANT", "ANT"),
                "powers", List.of("5", "05.000", "5 watts"))),
            source("two", Map.of("rigName", "Rig", "antennas", List.of(" ANT "))));
        var result = V2StationEquipmentConversion.convert(sources);
        assertThat(result.candidates().rigs()).containsExactly("Rig");
        assertThat(result.candidates().antennas()).containsExactly("ANT");
        assertThat(result.candidates().powers()).containsExactly("5");
        assertThat(result.effectiveDefaults()).isEqualTo(new Activity.Defaults("Rig", "ANT", null, "5", null, null));

        var differentCase = V2StationEquipmentConversion.convert(List.of(sources.getFirst(),
            source("different", Map.of("rigName", "rig", "antennas", List.of("ant")))));
        assertThat(differentCase.candidates().rigs()).containsExactly("Rig", "rig");
        assertThat(differentCase.candidates().antennas()).containsExactly("ANT", "ant");
        assertThat(differentCase.effectiveDefaults().rigs()).isNull();
        assertThat(differentCase.effectiveDefaults().antennas()).isNull();
    }

    @ParameterizedTest
    @CsvSource({"0,0", "0005.500 W,5.5", ".25w,0.25", "10 watt,10", "10 Watts,10", "100瓦特,100", "2.50瓦,2.5"})
    void recognizesOnlyExplicitNonnegativeWattValuesAndKeepsTheirOriginalSpelling(String original, String watts) {
        var result = V2StationEquipmentConversion.convert(List.of(source("one", Map.of("powers", List.of(original)))));
        assertThat(result.candidates().powers()).containsExactly(watts);
        assertThat(result.reconciliation().getFirst().powers()).containsExactly(
            new V2StationEquipmentConversion.PowerReview(original, watts, V2StationEquipmentConversion.PowerDisposition.WATTS));
    }

    @ParameterizedTest
    @ValueSource(strings = {"H", " M ", "L", "5-10W", "100mW", "0.1kW", "-1W", "NaN", "1e3", "5,5"})
    void unresolvedPowersRemainInReconciliationWithoutInventingAWattCandidate(String original) {
        var result = V2StationEquipmentConversion.convert(List.of(source("one", Map.of("powers", List.of(original)))));
        assertThat(result.candidates().powers()).isEmpty();
        assertThat(result.effectiveDefaults().powers()).isNull();
        assertThat(result.reconciliation().getFirst().powers()).containsExactly(
            new V2StationEquipmentConversion.PowerReview(original, null, V2StationEquipmentConversion.PowerDisposition.UNCONVERTED));
    }

    @Test
    void emptyValuesStayDistinctFromMissingListsAndDoNotReceiveInventedNames() {
        var result = V2StationEquipmentConversion.convert(List.of(source("missing", Map.of()),
            source("empty", Map.of("rigName", " ", "antennas", List.of(" "), "powers", List.of(" "),
                "modes", List.of(), "remarks", " "))));
        assertThat(result.candidates()).isEqualTo(Activity.Candidates.empty());
        assertThat(result.effectiveDefaults()).isEqualTo(Activity.Defaults.empty());
        var missing = result.reconciliation().getFirst();
        assertThat(missing.rigName()).isNull();
        assertThat(missing.antennas()).isNull();
        assertThat(missing.powers()).isNull();
        assertThat(missing.modes()).isNull();
        assertThat(missing.enabled()).isNull();
        var empty = result.reconciliation().get(1);
        assertThat(empty.rigName()).isEqualTo(" ");
        assertThat(empty.antennas()).containsExactly(" ");
        assertThat(empty.modes()).isEmpty();
        assertThat(empty.remarks()).isEqualTo(" ");
        assertThat(empty.powers()).containsExactly(new V2StationEquipmentConversion.PowerReview(
            " ", null, V2StationEquipmentConversion.PowerDisposition.BLANK));
        assertThat(V2StationEquipmentConversion.convert(List.of()).candidates()).isEqualTo(Activity.Candidates.empty());
    }

    @Test
    void candidateLimitsApplyAfterDeduplicationAndNeverTruncateTheSource() {
        String longest = "名".repeat(500);
        var fifty = IntStream.range(0, 50).mapToObj(i -> "天线" + i).toList();
        var valid = V2StationEquipmentConversion.convert(List.of(source("one", Map.of("rigName", " " + longest + " ",
            "antennas", fifty, "powers", List.of("9".repeat(32))))));
        assertThat(valid.candidates().rigs()).containsExactly(longest);
        assertThat(valid.candidates().antennas()).hasSize(50);
        assertThat(valid.candidates().powers()).containsExactly("9".repeat(32));
        var duplicates = java.util.Collections.nCopies(51, "ANT");
        var collapsed = V2StationEquipmentConversion.convert(List.of(source("same", Map.of("antennas", duplicates))));
        assertThat(collapsed.candidates().antennas()).containsExactly("ANT");
        var tooMany = source("one", Map.of("antennas", IntStream.range(0, 51).mapToObj(i -> "天线" + i).toList()));
        JsonNode before = JSON.valueToTree(tooMany.getData());
        assertProblem(() -> V2StationEquipmentConversion.convert(List.of(tooMany)), "TOO_MANY_CANDIDATES");
        assertThat(JSON.<JsonNode>valueToTree(tooMany.getData())).isEqualTo(before);
        assertProblem(() -> V2StationEquipmentConversion.convert(List.of(source("one", Map.of("rigName", "字".repeat(501))))),
            "CANDIDATE_TOO_LONG");
        assertProblem(() -> V2StationEquipmentConversion.convert(List.of(source("one", Map.of("powers", List.of("9".repeat(33)))))),
            "POWER_CANDIDATE_TOO_LONG");
    }

    @ParameterizedTest
    @ValueSource(strings = {"antennas", "powers", "modes"})
    void malformedArrayTypesAreExplicitProblemsAndDoNotExposeSourceContents(String field) {
        assertProblem(() -> V2StationEquipmentConversion.convert(List.of(source("one", Map.of(field, "private-value")))),
            "INVALID_FIELD_TYPE");
        assertProblem(() -> V2StationEquipmentConversion.convert(List.of(source("one", Map.of(field, List.of(10))))),
            "INVALID_FIELD_TYPE");
    }

    @Test
    void duplicateOrWrongSourceIdentityAndInvalidFlagsCannotSilentlyChangeCandidateMeaning() {
        var one = source("one", Map.of("rigName", "A"));
        assertProblem(() -> V2StationEquipmentConversion.convert(List.of(one, source("one", Map.of("rigName", "B")))),
            "DUPLICATE_SOURCE_ID");
        one.getData().put("kind", "EquipmentCatalogEntry");
        assertProblem(() -> V2StationEquipmentConversion.convert(List.of(one)), "SOURCE_IDENTITY_MISMATCH");
        var flag = source("flag", Map.of());
        flag.getData().put("status", Map.of("enabled", "false"));
        assertProblem(() -> V2StationEquipmentConversion.convert(List.of(flag)), "INVALID_FIELD_TYPE");
        assertProblem(() -> V2StationEquipmentConversion.convert(null), "SOURCES_REQUIRED");
    }

    private static void assertProblem(Runnable action, String code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(V2StationEquipmentConversion.InvalidConversion.class,
            error -> assertThat(error.code()).isEqualTo(code)).hasMessageNotContaining("private-value");
    }

    private static Unstructured source(String id, Map<String, ?> fields) {
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        data.put("kind", "StationEquipment");
        data.put("metadata", Map.of("name", id));
        data.put("spec", new LinkedHashMap<>(fields));
        return new Unstructured(data);
    }
}
