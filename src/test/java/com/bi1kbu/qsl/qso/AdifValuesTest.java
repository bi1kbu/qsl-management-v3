package com.bi1kbu.qsl.qso;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class AdifValuesTest {
    @Test
    void exposesCurrentModesAndTheirModeSpecificSubmodes() {
        assertThat(AdifValues.isMode(" ssb ")).isTrue();
        assertThat(AdifValues.isMode("C4FM")).isFalse();
        assertThat(AdifValues.isImportOnlyMode("c4fm")).isTrue();
        assertThat(AdifValues.isSubmode("DIGITALVOICE", "c4fm")).isTrue();
        assertThat(AdifValues.isSubmode("SSB", "C4FM")).isFalse();
        assertThat(AdifValues.isSubmode("MFSK", "JTTY")).isTrue();
        assertThat(AdifValues.isSubmode("MFSK", "MFSK128")).isTrue();
        assertThat(AdifValues.isSubmode("MFSK", "MFSK128L")).isTrue();
        assertThat(AdifValues.isSubmode("PSK", "PSK125C12")).isTrue();
        assertThat(AdifValues.isSubmode("DYNAMIC", "VARA FM 9600")).isTrue();
        assertThat(AdifValues.isSubmode("MFSK", "JTTY FAST")).isFalse();
        assertThat(AdifValues.submodesFor("unknown")).isEmpty();
    }

    @Test
    void matchesBandsAndFrequenciesAtOfficialInclusiveEdges() {
        assertThat(AdifValues.isBand(" 70CM ")).isTrue();
        assertThat(AdifValues.isBand("70m")).isFalse();
        assertThat(AdifValues.frequencyWithinBand(new BigDecimal("0.1357"), "2190m")).isTrue();
        assertThat(AdifValues.frequencyWithinBand(new BigDecimal("0.1378"), "2190m")).isTrue();
        assertThat(AdifValues.frequencyWithinBand(new BigDecimal("0.1379"), "2190m")).isFalse();
        assertThat(AdifValues.frequencyWithinBand(new BigDecimal("54"), "6m")).isTrue();
        assertThat(AdifValues.frequencyWithinBand(new BigDecimal("54"), "5m")).isFalse();
        assertThat(AdifValues.frequencyWithinBand(new BigDecimal("54.000001"), "5m")).isTrue();
        assertThat(AdifValues.bandsForFrequency(new BigDecimal("14.350"))).containsExactly("20m");
        assertThat(AdifValues.bandsForFrequency(null)).isEmpty();
    }

    @Test
    void matchesCurrentPropagationContinentAndSectionValues() {
        assertThat(AdifValues.isPropMode("gwave")).isTrue();
        assertThat(AdifValues.isPropMode("GROUNDWAVE")).isFalse();
        assertThat(AdifValues.isCont("an")).isTrue();
        assertThat(AdifValues.isCont("EUROPE")).isFalse();
        assertThat(AdifValues.isArrlSect("GH")).isTrue();
        assertThat(AdifValues.isArrlSect("MAR")).isTrue();
        assertThat(AdifValues.isArrlSect("ZZ")).isFalse();
    }

    @Test
    void recognizesOfficialDxccCodesIncludingDeletedHistoricalEntities() {
        assertThat(AdifValues.isDxcc(0)).isTrue();
        assertThat(AdifValues.isDxcc("002")).isTrue();
        assertThat(AdifValues.isDxcc(2)).isTrue();
        assertThat(AdifValues.isDxcc(318)).isTrue();
        assertThat(AdifValues.isDxcc(514)).isTrue();
        assertThat(AdifValues.isDxcc(521)).isTrue();
        assertThat(AdifValues.isDxcc(522)).isTrue();
        assertThat(AdifValues.isDxcc(73)).isFalse();
        assertThat(AdifValues.isDxcc(523)).isFalse();
        assertThat(AdifValues.isDxcc("-1")).isFalse();
        assertThat(AdifValues.isDxcc("not-a-code")).isFalse();
    }
}
