package com.bi1kbu.qsl.eqsl.render;

import java.awt.Font;
import java.awt.FontFormatException;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Loads bundled physical fonts for server rendering without system-font substitution. */
@Component
public final class EqslFonts {
    private final Map<String, Font> fonts;
    private final List<Option> options;

    public EqslFonts() {
        fonts = Map.of(
            "noto-sans-sc", load("NotoSansSC-Regular.otf"),
            "noto-serif-sc", load("NotoSerifSC-Regular.otf"),
            "noto-sans-mono-cjk-sc", load("NotoSansMonoCJKsc-Regular.otf"),
            "harmonyos-sans-sc", load("HarmonyOS_Sans_SC_Regular.ttf"));
        options = List.of(
            option("noto-sans-sc", "Noto 中文黑体"),
            option("noto-serif-sc", "Noto 中文宋体"),
            option("noto-sans-mono-cjk-sc", "Noto 中文等宽黑体"),
            option("harmonyos-sans-sc", "HarmonyOS Sans SC（鸿蒙黑体）"));
    }

    public List<Option> options() { return options; }

    /** Font is immutable; callers derive the requested size and bold/italic style. */
    public Font font(String id) { return selected(id); }

    public record Option(String id, String label, String family) { }

    private Option option(String id, String label) {
        return new Option(id, label, font(id).getFamily(Locale.ROOT));
    }

    private Font selected(String id) {
        if (id == null || !fonts.containsKey(id)) { throw new IllegalArgumentException("未知的电子卡字体"); }
        return fonts.get(id);
    }

    private static Font load(String fileName) {
        String resource = "/eqsl/fonts/" + fileName;
        try (var input = EqslFonts.class.getResourceAsStream(resource)) {
            if (input == null) { throw new IllegalStateException("内置字体资源缺失：" + resource); }
            return Font.createFont(Font.TRUETYPE_FONT, input);
        } catch (IOException | FontFormatException failure) {
            throw new IllegalStateException("内置字体无法加载：" + resource, failure);
        }
    }
}
