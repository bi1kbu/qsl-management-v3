package com.bi1kbu.qsl.exportcsv;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** CSV download encoding; it never changes the stored business text. */
final class CsvWriter {
    private CsvWriter() { }

    static byte[] write(List<String> headers, List<? extends List<?>> rows) {
        // Excel uses the UTF-8 signature to recognize Chinese when opening a CSV directly.
        var text = new StringBuilder("\uFEFF");
        row(text, headers);
        for (var values : rows) {
            if (values.size() != headers.size()) {
                throw new IllegalArgumentException("CSV columns do not match the header");
            }
            row(text, values);
        }
        return text.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void row(StringBuilder output, List<?> values) {
        for (int index = 0; index < values.size(); index++) {
            if (index > 0) { output.append(','); }
            Object value = values.get(index);
            String text = value == null ? "" : value instanceof BigDecimal number ? number.toPlainString() : value.toString();
            if (!(value instanceof Number) && formula(text)) { text = "'" + text; }
            output.append('"').append(text.replace("\"", "\"\"")).append('"');
        }
        output.append("\r\n");
    }

    private static boolean formula(String text) {
        if (text.isEmpty()) { return false; }
        // A quoted CSV cell can still be interpreted as a formula by spreadsheet software.
        if (text.charAt(0) == '\t' || text.charAt(0) == '\r' || text.charAt(0) == '\n') { return true; }
        int index = 0;
        while (index < text.length() && (Character.isWhitespace(text.charAt(index))
            || Character.isSpaceChar(text.charAt(index)) || text.charAt(index) == '\uFEFF')) { index++; }
        return index < text.length() && "=+-@".indexOf(text.charAt(index)) >= 0;
    }
}
