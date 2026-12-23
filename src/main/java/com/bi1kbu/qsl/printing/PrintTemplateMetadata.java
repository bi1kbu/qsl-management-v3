package com.bi1kbu.qsl.printing;

import com.bi1kbu.qsl.card.Card;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;

/** 已校验的共享模板只需读取一次 JSON 树，底图按存储内容参与修订，无需解码。 */
record PrintTemplateMetadata(String templateRevision, BindingHints bindingHints) {
    private static final ObjectWriter SORTED = JsonMapper.builder()
        .enable(JsonNodeFeature.WRITE_PROPERTIES_SORTED).build().writer();
    private static final BindingHints MANUAL = new BindingHints(List.of(), null);
    private static final BindingHints EYEBALL = new BindingHints(
        List.of(Card.Type.EYEBALL_ONLINE, Card.Type.EYEBALL_OFFLINE), null);
    private static final BindingHints CARD = new BindingHints(
        List.of(Card.Type.QSL, Card.Type.EYEBALL_ONLINE, Card.Type.EYEBALL_OFFLINE), 1L);

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record BindingHints(List<Card.Type> supportedTypes, Long qsoCapacity) { }

    static PrintTemplateMetadata of(PrintConfiguration template) {
        var spec = template.getSpec();
        if (spec.kind() != PrintConfiguration.Kind.TEMPLATE) {
            throw new IllegalArgumentException("仅共享模板可用于卡款关联");
        }
        var root = (ObjectNode) PrintUpload.parseJson(spec.document().json());
        root.remove(List.of("id", "name"));
        return new PrintTemplateMetadata(revision(root), hints(root));
    }

    // tr1 只排序对象属性，保留字段、元素、绘制顺序及发射地点优先级等数组的原始顺序。
    private static String revision(ObjectNode root) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            SORTED.writeValue(new DigestOutputStream(OutputStream.nullOutputStream(), digest), root);
            return "tr1-" + HexFormat.of().formatHex(digest.digest());
        } catch (IOException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException("无法计算套打模板修订标识", failure);
        }
    }

    private static BindingHints hints(JsonNode root) {
        var used = new HashSet<String>();
        for (var element : root.path("elements")) {
            if ("text".equals(element.path("type").textValue()) && element.path("printable").asBoolean(true)
                && element.has("binding")) {
                used.add(element.get("binding").textValue());
            }
        }
        boolean card = false;
        boolean eyeball = false;
        var qsos = new HashSet<Integer>();
        int highest = -1;
        for (var field : root.path("fields")) {
            if (!field.has("systemKey") || !used.contains(field.path("name").textValue())) { continue; }
            String key = field.get("systemKey").textValue();
            if (key.startsWith("qsos[")) {
                int index = Integer.parseInt(key, "qsos[".length(), key.indexOf(']'), 10);
                qsos.add(index);
                highest = Math.max(highest, index);
            } else if (key.startsWith("eyeball.")) {
                eyeball = true;
            } else if (key.startsWith("card.")) {
                card = true;
            } else {
                return MANUAL;
            }
        }
        if (!qsos.isEmpty()) {
            if (eyeball || highest + 1 != qsos.size()) { return MANUAL; }
            return new BindingHints(List.of(Card.Type.QSL), (long) qsos.size());
        }
        if (eyeball) { return EYEBALL; }
        return card ? CARD : MANUAL;
    }
}
