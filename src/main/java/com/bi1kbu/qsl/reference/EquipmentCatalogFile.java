package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.api.InputText;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;

public record EquipmentCatalogFile(Integer version, List<Brand> brands, List<Model> models) {
    public static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final int VERSION = 1;
    static final int MAX_ENTRIES = 10_000;
    private static final JsonMapper JSON = JsonMapper.builder()
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).build();

    public record Brand(String name, String chineseName) { }

    @JsonIgnoreProperties("ratedPower")
    public record Model(EquipmentModel.Category category, String brand, String model, String chineseName,
                        List<String> aliases, String source) { }

    public record ImportResult(int brandsAdded, int brandsSkipped, int modelsAdded, int modelsSkipped) { }

    static EquipmentCatalogFile read(byte[] bytes) {
        if (bytes.length > MAX_BYTES) { throw tooLarge(); }
        EquipmentCatalogFile file;
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            file = JSON.readValue(text, EquipmentCatalogFile.class);
        } catch (CharacterCodingException | JacksonException error) {
            throw InputText.invalid("无法读取设备目录，请选择有效的 UTF-8 JSON 文件");
        }
        if (file == null || !Integer.valueOf(VERSION).equals(file.version())) {
            throw InputText.invalid("此设备目录的文件版本不受支持");
        }
        if (file.brands() == null || file.models() == null) {
            throw InputText.invalid("设备目录缺少品牌或型号清单");
        }
        checkSize(file.brands(), file.models());
        return file;
    }

    static byte[] write(List<Brand> brands, List<Model> models) {
        checkSize(brands, models);
        byte[] bytes = JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(new EquipmentCatalogFile(VERSION, brands, models));
        if (bytes.length > MAX_BYTES) { throw tooLarge(); }
        return bytes;
    }

    static void checkSize(List<Brand> brands, List<Model> models) {
        if ((long) brands.size() + models.size() > MAX_ENTRIES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "设备目录最多支持 10,000 项品牌和型号");
        }
    }

    public static ResponseStatusException tooLarge() {
        return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "设备目录文件不能超过 8 MiB");
    }
}
