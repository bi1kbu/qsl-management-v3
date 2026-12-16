package com.bi1kbu.qsl.backup;

import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import run.halo.app.infra.utils.JsonUtils;

/** UTF-8 JSON for one bounded object per file, using Halo's serialization configuration. */
public final class BackupJson {
    public static final long MAX_BYTES = 16L * 1024 * 1024;
    private static final ObjectMapper MAPPER = mapper();

    private BackupJson() { }

    private static ObjectMapper mapper() {
        var mapper = JsonUtils.mapper().copy()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        mapper.getFactory().setStreamReadConstraints(StreamReadConstraints.builder()
            .maxStringLength((int) MAX_BYTES).maxNumberLength(1000).maxNestingDepth(500).build());
        return mapper;
    }

    public static void write(Path file, Object value) throws IOException {
        write(file, value, MAX_BYTES);
    }

    static void write(Path file, Object value, long limit) throws IOException {
        checkLimit(limit);
        boolean created = false;
        try {
            OutputStream out = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            created = true;
            try (var bounded = new LimitedOutput(out, limit)) {
                MAPPER.writeValue(bounded, value);
            }
        } catch (IOException | RuntimeException e) {
            if (created) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException cleanup) {
                    e.addSuppressed(cleanup);
                }
            }
            throw e;
        }
    }

    public static <T> T read(Path file, Class<T> type) throws IOException {
        return read(file, type, MAX_BYTES);
    }

    static <T> T read(Path file, Class<T> type, long limit) throws IOException {
        checkLimit(limit);
        var attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.size() > limit) {
            throw new IOException("JSON file is not regular or exceeds limit");
        }
        var decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
        try (var in = new LimitedInput(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS), limit);
             var reader = new InputStreamReader(in, decoder)) {
            T value = MAPPER.readValue(reader, type);
            if (value == null) {
                throw new IOException("Expected a JSON object");
            }
            return value;
        }
    }

    static <T> T convert(JsonNode value, Class<T> type) throws IOException {
        return MAPPER.treeToValue(value, type);
    }

    private static void checkLimit(long limit) {
        if (limit < 0 || limit > MAX_BYTES) {
            throw new IllegalArgumentException("Invalid JSON limit");
        }
    }

    private static final class LimitedOutput extends FilterOutputStream {
        private final long limit;
        private long count;
        private LimitedOutput(OutputStream out, long limit) { super(out); this.limit = limit; }
        @Override public void write(int value) throws IOException {
            if (count == limit) { throw new IOException("JSON exceeds limit"); }
            out.write(value);
            count++;
        }
        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            if (length > limit - count) { throw new IOException("JSON exceeds limit"); }
            out.write(bytes, offset, length);
            count += length;
        }
    }

    private static final class LimitedInput extends FilterInputStream {
        private final long limit;
        private long count;
        private LimitedInput(InputStream in, long limit) { super(in); this.limit = limit; }
        @Override public int read() throws IOException {
            int value = in.read();
            if (value != -1 && count++ >= limit) { throw new IOException("JSON exceeds limit"); }
            return value;
        }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) { return 0; }
            int allowed = (int) Math.min(length, Math.min(Integer.MAX_VALUE, limit - count + 1));
            int n = in.read(bytes, offset, allowed);
            if (n > 0) {
                count += n;
                if (count > limit) { throw new IOException("JSON exceeds limit"); }
            }
            return n;
        }
    }
}
