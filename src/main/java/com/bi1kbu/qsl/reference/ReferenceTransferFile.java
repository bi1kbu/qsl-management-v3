package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.api.InputText;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;

final class ReferenceTransferFile {
    static final int MAX_ENTRIES = 10_000;
    private static final int VERSION = 1;
    private static final JsonMapper JSON = JsonMapper.builder()
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).build();

    private ReferenceTransferFile() { }

    record Catalog<T>(Integer version, String kind, List<T> entries) { }

    record BureauEntry(String name, String country, String recipient, String addressLine1, String addressLine2,
                       String postalCode, String serviceArea, String phone, String email, String instructions,
                       String verifiedAt, Boolean enabled) {
        static BureauEntry from(Bureau.Spec spec) {
            return new BureauEntry(spec.name(), spec.country(), spec.recipient(), spec.addressLine1(),
                spec.addressLine2(), spec.postalCode(), spec.serviceArea(), spec.phone(), spec.email(),
                spec.instructions(), time(spec.verifiedAt()), spec.enabled());
        }

        BureauModels.Input input() {
            return new BureauModels.Input(null, null, name, country, recipient, addressLine1, addressLine2,
                postalCode, serviceArea, phone, email, instructions, parseTime(verifiedAt), enabled);
        }
    }

    record BureauKey(String name, String country, String addressLine1, String addressLine2) {
        static BureauKey from(Bureau.Spec spec) {
            return new BureauKey(spec.name(), spec.country(), spec.addressLine1(), spec.addressLine2());
        }

        BureauKey normalized() {
            return new BureauKey(key(name), key(country), key(addressLine1), key(addressLine2));
        }

        private static String key(String value) { return value == null ? null : ReferenceText.key(value); }
    }

    record ProfileEntry(String subject, String note, String email, String phone, List<CandidateEntry> candidates,
                        List<AddressEntry> addresses, SharedProfile.ReceivingMethod receivingMethod,
                        BureauKey receivingBureau) { }

    record CandidateEntry(SharedProfile.Field field, String value, String model, String source) { }

    record AddressEntry(String recipient, String country, String addressLine1, String addressLine2,
                        String postalCode, String phone, String email, String instructions, String source,
                        String verifiedAt, Boolean preferred) {
        static AddressEntry from(SharedProfile.Address address, boolean preferred) {
            return new AddressEntry(address.recipient(), address.country(), address.addressLine1(),
                address.addressLine2(), address.postalCode(), address.phone(), address.email(),
                address.instructions(), address.source(), time(address.verifiedAt()), preferred);
        }
    }

    static <T> List<T> read(byte[] bytes, String kind, Class<T> entryType) {
        checkBytes(bytes);
        Catalog<T> catalog;
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            var header = JSON.readTree(text);
            if (header == null || !header.isObject() || !header.path("version").isInt()
                || header.path("version").intValue() != VERSION || !kind.equals(header.path("kind").textValue())) {
                throw InputText.invalid("文件类型或版本不匹配，请选择对应资料的导出文件");
            }
            catalog = JSON.treeToValue(header, JSON.getTypeFactory().constructParametricType(Catalog.class, entryType));
        } catch (CharacterCodingException | JacksonException failure) {
            throw InputText.invalid("请选择有效的 UTF-8 JSON 资料文件");
        }
        if (catalog.entries() == null) { throw InputText.invalid("文件缺少资料清单"); }
        checkCount(catalog.entries());
        return catalog.entries();
    }

    static <T> byte[] write(String kind, List<T> entries) {
        checkCount(entries);
        byte[] bytes = JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(new Catalog<>(VERSION, kind, entries));
        checkBytes(bytes);
        return bytes;
    }

    static Instant parseTime(String value) {
        if (value == null) { return null; }
        try { return Instant.parse(value); }
        catch (DateTimeParseException failure) { throw InputText.invalid("核实时间须为 UTC ISO 日期时间"); }
    }

    private static String time(Instant value) { return value == null ? null : value.toString(); }

    private static void checkCount(List<?> entries) {
        if (entries.size() > MAX_ENTRIES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "每份资料文件最多支持 10,000 条记录");
        }
    }

    private static void checkBytes(byte[] bytes) {
        if (bytes.length > EquipmentCatalogFile.MAX_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "资料文件不能超过 8 MiB");
        }
    }
}
