package com.bi1kbu.qsl.importlog;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

final class ImportFiles {
    static final int MAX_BYTES = 16 * 1024 * 1024;
    private ImportFiles() { }
    static ResponseStatusException tooLarge() {
        return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
            "单个导入文件最多 16 MiB（16,777,216 字节），请拆分后导入");
    }
    static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }
    static String name(String prefix, String identity) {
        return prefix + "-" + UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
    }
    /** Multipart content has already been consumed for hashing; Halo receives the same original bytes. */
    static FilePart part(String filename, byte[] bytes, HttpHeaders headers) {
        return new FilePart() {
            @Override public String filename() { return filename; }
            @Override public String name() { return "file"; }
            @Override public HttpHeaders headers() { return headers; }
            @Override public Flux<DataBuffer> content() {
                return Flux.defer(() -> Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(bytes)));
            }
            @Override public Mono<Void> transferTo(Path destination) {
                return Mono.fromCallable(() -> Files.write(destination, bytes))
                    .subscribeOn(Schedulers.boundedElastic()).then();
            }
        };
    }
}
