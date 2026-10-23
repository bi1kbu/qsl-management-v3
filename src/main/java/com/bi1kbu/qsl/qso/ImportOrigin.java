package com.bi1kbu.qsl.qso;

import com.bi1kbu.qsl.adif.AdifDocument;
import java.util.List;

/** Immutable source provenance for a QSO created by an import. */
public record ImportOrigin(String batchId, int recordNumber, String fileSha256, String filename,
                           String sourceSoftware, List<AdifDocument.Field> fields,
                           List<AdifDocument.Definition> definitions) {
    public ImportOrigin {
        fields = List.copyOf(fields);
        definitions = List.copyOf(definitions);
    }
}
