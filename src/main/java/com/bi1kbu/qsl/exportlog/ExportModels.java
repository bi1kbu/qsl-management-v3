package com.bi1kbu.qsl.exportlog;

import java.util.List;

/** Page-local export requests and previews; no export job or duplicate QSO is persisted. */
public final class ExportModels {
    private ExportModels() {}

    public enum Scope { SELECTED, FILTERED }
    public enum Format { ADI, ADX, CABRILLO_RST, CABRILLO_GRID }
    public record Filters(String from, String to, String activityId, String band,
                          String mode, String call, String keyword, boolean deleted, String tag) {
        public Filters(String from, String to, String activityId, String band,
                       String mode, String call, String keyword, boolean deleted) {
            this(from, to, activityId, band, mode, call, keyword, deleted, null);
        }
    }
    public record Correction(String qsoId, String fieldName, String value) {}
    public record Version(String qsoId, Long version) {}
    public record Request(Scope scope, List<String> qsoIds, Filters filters, Format format,
                          List<Correction> corrections, List<Version> versions,
                          boolean acknowledgeOmissions) {}
    public record OutputField(String name, String original, String value, boolean editable) {}
    public record Row(String qsoId, String call, String qsoDate, List<OutputField> fields) {}
    public record Issue(String qsoId, String fieldName, String code, String message,
                        boolean blocking, boolean omitted) {}
    public record Preview(Format format, List<Version> versions, List<Row> rows,
                          List<Issue> issues, boolean canDownload) {}
    public record File(String filename, byte[] bytes) {}
}
