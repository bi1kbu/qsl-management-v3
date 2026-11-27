package com.bi1kbu.qsl.eqsl.render;

import com.bi1kbu.qsl.api.RequestIdentity;
import java.awt.Font;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

public final class EqslTestFonts {
    public static final byte[] BYTES = bytes();
    public static final String ID = EqslFontFiles.identity(BYTES);
    public static final Font FONT = EqslFontFiles.parse(BYTES);
    public static final Map<String, Font> RENDER_FONTS = Map.of(ID, FONT, "noto-sans-sc", FONT,
        "noto-sans-mono-cjk-sc", FONT, "harmonyos-sans-sc", FONT);

    private EqslTestFonts() { }

    public static EqslFont record() {
        var font = new EqslFont();
        font.setMetadata(RequestIdentity.metadata(ID));
        font.setSpec(new EqslFont.Spec("QSL Test Sans Regular", "QSL Test Sans", BYTES.length, true, Instant.EPOCH));
        return font;
    }

    public static Path stage(Path folder) throws IOException {
        Path target = folder.resolve("fonts").resolve(ID);
        Files.createDirectories(target.getParent());
        return Files.write(target, BYTES);
    }

    private static byte[] bytes() {
        try (var source = EqslTestFonts.class.getResourceAsStream("/eqsl/QslTestSans.otf")) {
            return source.readAllBytes();
        } catch (IOException error) { throw new IllegalStateException(error); }
    }
}
