package com.bi1kbu.qsl.qso;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.adif.AdifRetainedValues;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class QsoImportMutationsTest {
    private final SourceIdentity identity = new SourceIdentity("logger-library", "record", "r-42");
    private final QsoFields fields = new QsoFields(null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null);

    @Test
    void sourceVersionUsesTheSameSemanticEqualityAsRetainedValueMerge() {
        var adiApp = value("APP_VENDOR_BIRTHDAY", "19470726", "D", null,
                Map.of("PROGRAMID", "Vendor", "FIELDNAME", "Birthday"));
        var adxApp = value("app_vendor_birthday", "19470726", "d", null,
                Map.of("PROGRAMID", "different serialization", "FIELDNAME", "birthday"));
        var adiUser = value("SIZE", "M", "E", definition("1", "SIZE", "E", "{S,M}",
                Map.of("FIELDID", "1", "FIELDNAME", "SIZE", "TYPE", "E", "ENUM", "{S,M}")), Map.of());
        var adxUser = value("size", "M", "e", definition("12", "size", "e", "{s,m}",
                Map.of("fieldid", "12", "fieldname", "size", "type", "e", "enum", "{s,m}")), Map.of());

        assertThat(version(adiApp)).isEqualTo(version(adxApp));
        assertThat(version(adiUser)).isEqualTo(version(adxUser));
        assertThat(version(adiUser)).isNotEqualTo(version(value("SIZE", "M", "E",
                definition("2", "SIZE", "E", "{M,L}", Map.of()), Map.of())));
        assertThat(version(adiUser)).isNotEqualTo(version(value("SIZE", "L", "E",
                definition("1", "SIZE", "E", "{S,M}", Map.of()), Map.of())));
    }

    private String version(AdifRetainedValues.Value value) {
        return QsoImportMutations.sourceVersion(identity, fields, List.of(value));
    }

    private static AdifRetainedValues.Value value(String name, String text, String type,
            AdifDocument.Definition definition, Map<String, String> attributes) {
        return new AdifRetainedValues.Value(new AdifDocument.Field(name, text, type, attributes), definition, type);
    }

    private static AdifDocument.Definition definition(String id, String name, String type, String enumeration,
            Map<String, String> attributes) {
        var source = new AdifDocument.Field("USERDEF" + id, name, null, Map.of());
        return new AdifDocument.Definition(id, name, type, enumeration, null, attributes, source);
    }
}
