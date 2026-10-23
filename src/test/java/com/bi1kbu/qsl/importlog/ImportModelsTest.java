package com.bi1kbu.qsl.importlog;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.adif.AdifMapper;
import com.bi1kbu.qsl.adif.AdifParser;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class ImportModelsTest {
    @Test
    void previewKeepsExactDecimalAndLargeIntegerAsStringsAndMissingFactsAsNull() {
        String text = "<FREQ:18>14.250000000000001<SRX:16>9007199254740993<EOR>";
        var document = new AdifParser().parse(text.getBytes(StandardCharsets.US_ASCII), AdifParser.Format.ADI);
        var mapping = new AdifMapper().mapAll(document, AdifParser.Format.ADI).getFirst();
        assertThat(mapping.issues()).isEmpty();
        var json = JsonMapper.builder().build().valueToTree(ImportModels.Mapping.from(mapping));
        assertThat(json.path("fields").path("freq").asString()).isEqualTo("14.250000000000001");
        assertThat(json.path("fields").path("details").path("srx").asString()).isEqualTo("9007199254740993");
        assertThat(json.path("fields").path("qsoDate").isNull()).isTrue();
    }
}
