package com.bi1kbu.qsl.api;

import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import run.halo.app.extension.Metadata;

public final class RequestIdentity {
    private RequestIdentity() {
    }

    public static String name(String resource, String scope, String requestId) {
        String key = InputText.required(requestId, "请求编号", 36);
        try {
            if (!UUID.fromString(key).toString().equals(key)) {
                throw new IllegalArgumentException("Noncanonical UUID");
            }
        } catch (IllegalArgumentException error) {
            throw InputText.invalid("请求编号须为标准小写 UUID");
        }
        return resource + "-" + UUID.nameUUIDFromBytes(
            (scope + ":" + key).getBytes(StandardCharsets.UTF_8));
    }

    public static Metadata metadata(String name) {
        var metadata = new Metadata();
        metadata.setName(name);
        return metadata;
    }

    /** Retains original command identity without retaining another business snapshot. */
    public static String digest(String... values) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String value : values) {
                byte[] bytes = value == null ? null : value.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(Integer.BYTES)
                    .putInt(bytes == null ? -1 : bytes.length).array());
                if (bytes != null) {
                    digest.update(bytes);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("JVM does not provide SHA-256", error);
        }
    }
}
