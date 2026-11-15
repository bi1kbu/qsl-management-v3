package com.bi1kbu.qsl.backup;

import java.time.Instant;
import java.util.List;

/** Explicit format version; importing an unknown version is never a best-effort conversion. */
public record BackupManifest(int format, Instant createdAt, String validatedHaloVersion,
    List<RecordFile> records, List<AttachmentFile> attachments) {
    public static final int FORMAT = 3;
    public record RecordFile(String kind, String name, String path, long size, String sha256) { }
    public record AttachmentFile(String name, String metadataPath, String metadataSha256, String originalOwner,
        String relativePath, String filePath, long size, String sha256, String missingReason) { }
}
