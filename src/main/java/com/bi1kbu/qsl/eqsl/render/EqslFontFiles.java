package com.bi1kbu.qsl.eqsl.render;

import com.bi1kbu.qsl.api.InputText;
import java.awt.Font;
import java.awt.FontFormatException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Immutable font bytes below the private Halo work directory, outside attachment serving. */
@Component
public final class EqslFontFiles {
    public static final int MAX_BYTES = 24 * 1024 * 1024;
    private final Environment environment;

    public EqslFontFiles(Environment environment) { this.environment = environment; }

    public static String identity(byte[] bytes) {
        try { return "font-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    public static Font parse(byte[] bytes) {
        if (bytes.length < 12 || bytes.length > MAX_BYTES) { throw InputText.invalid("字体须在 24 MiB 以内"); }
        int signature = ByteBuffer.wrap(bytes).getInt();
        if (signature != 0x00010000 && signature != 0x4f54544f) {
            throw InputText.invalid("请选择单字体 TTF 或 OTF 文件");
        }
        try { return Font.createFont(Font.TRUETYPE_FONT, new ByteArrayInputStream(bytes)); }
        catch (IOException | FontFormatException failure) {
            throw InputText.invalid("字体文件无法解析，请选择有效的 TTF 或 OTF 文件");
        }
    }

    public static boolean validId(String id) { return id != null && id.matches("font-[a-f0-9]{64}"); }

    public byte[] read(EqslFont font) throws IOException { return readAt(path(font), font); }

    public static byte[] readAt(Path path, EqslFont font) throws IOException {
        String id = font.getMetadata().getName();
        var spec = font.getSpec();
        if (!validId(id) || spec == null || spec.size() < 12 || spec.size() > MAX_BYTES
            || spec.label() == null || spec.label().isBlank() || spec.family() == null || spec.family().isBlank()
            || spec.createdAt() == null) {
            throw conflict("电子卡字体记录无效");
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) != spec.size()) {
            throw conflict("电子卡字体文件缺失或大小不一致");
        }
        try (var source = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = source.readNBytes(spec.size() + 1);
            if (bytes.length != spec.size() || !id.equals(identity(bytes))) {
                throw conflict("电子卡字体文件内容与记录不一致");
            }
            return bytes;
        }
    }

    public void save(EqslFont font, byte[] bytes) throws IOException {
        Path target = path(font);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            readAt(target, font);
            return;
        }
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), "upload-", ".tmp");
        try {
            Files.write(temporary, bytes);
            Files.move(temporary, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(temporary); }
    }

    private Path path(EqslFont font) {
        String id = font.getMetadata().getName();
        if (!validId(id)) { throw conflict("电子卡字体编号无效"); }
        Path root = Path.of(environment.getRequiredProperty("halo.work-dir")).toAbsolutePath().normalize();
        Path data = root.resolve("qsl");
        Path directory = data.resolve("eqsl-fonts");
        if (Files.isSymbolicLink(data) || Files.isSymbolicLink(directory)) { throw conflict("电子卡字体目录无效"); }
        return directory.resolve(id);
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
