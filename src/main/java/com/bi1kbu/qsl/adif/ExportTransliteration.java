package com.bi1kbu.qsl.adif;

import com.github.houbb.pinyin.constant.enums.PinyinStyleEnum;
import com.github.houbb.pinyin.util.PinyinHelper;
import java.util.Locale;
import java.util.Map;

/** Converts only Han text and an explicit set of punctuation for ASCII ADIF text fields. */
public final class ExportTransliteration {
    private static final Map<Integer, String> PUNCTUATION = Map.ofEntries(
            Map.entry((int) '，', ","), Map.entry((int) '。', "."),
            Map.entry((int) '、', ","), Map.entry((int) '：', ":"),
            Map.entry((int) '；', ";"), Map.entry((int) '！', "!"),
            Map.entry((int) '？', "?"), Map.entry((int) '（', "("),
            Map.entry((int) '）', ")"), Map.entry((int) '“', "\""),
            Map.entry((int) '”', "\""), Map.entry((int) '‘', "'"),
            Map.entry((int) '’', "'"));

    private ExportTransliteration() {}

    public record Conversion(String value, String unsupported) {
        public boolean valid() { return unsupported == null; }
    }

    public static Conversion convert(String source) {
        var output = new StringBuilder();
        var han = new StringBuilder();
        for (int index = 0; index < source.length();) {
            int codePoint = source.codePointAt(index);
            index += Character.charCount(codePoint);
            if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN) {
                han.appendCodePoint(codePoint);
                continue;
            }
            boolean afterHan = !han.isEmpty();
            String failed = flushHan(output, han);
            if (failed != null) return new Conversion(null, failed);
            if (codePoint >= 0x20 && codePoint <= 0x7e || codePoint == '\r' || codePoint == '\n') {
                if (afterHan && Character.isLetterOrDigit(codePoint)) output.append(' ');
                output.appendCodePoint(codePoint);
            } else if (PUNCTUATION.containsKey(codePoint)) {
                output.append(PUNCTUATION.get(codePoint));
            } else {
                return new Conversion(null, new String(Character.toChars(codePoint)));
            }
        }
        String failed = flushHan(output, han);
        return failed == null ? new Conversion(output.toString(), null) : new Conversion(null, failed);
    }

    private static String flushHan(StringBuilder output, StringBuilder han) {
        if (han.isEmpty()) return null;
        String syllables = PinyinHelper.toPinyin(han.toString(), PinyinStyleEnum.INPUT)
                .toUpperCase(Locale.ROOT);
        if (!syllables.matches("[A-Z]+(?: [A-Z]+)*")) return han.toString();
        if (output.length() > 0 && Character.isLetterOrDigit(output.charAt(output.length() - 1))) output.append(' ');
        output.append(syllables.replace(" ", ""));
        han.setLength(0);
        return null;
    }

}
