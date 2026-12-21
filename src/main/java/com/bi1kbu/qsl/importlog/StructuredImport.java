package com.bi1kbu.qsl.importlog;

import com.bi1kbu.qsl.adif.AdifDocument.Field;
import com.bi1kbu.qsl.adif.AdifMapper.Mapping;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.qso.QsoDetails;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.spi.QsoImportService.Row;
import com.bi1kbu.qsl.spi.QsoImportService.Submission;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** A fully checked selection, ready to freeze before creating an activity or writing any rows. */
record StructuredImport(String batchId, String digest, String callsignId, String activityId,
                        String activityName, String filename, String fileSha256, String software,
                        List<Field> headers, List<Mapping> rows) {
    private static final JsonMapper JSON = JsonMapper.builder()
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();

    static StructuredImport prepare(Submission input, String callsignId, String station) {
        String activityId = input.activityId() == null ? null : InputText.required(input.activityId(), "活动ID", 100);
        String name = InputText.required(input.activityName(), "活动名称", 200);
        if (input.eventDate() == null) { throw InputText.invalid("场次日期不能为空"); }
        String filename = InputText.required(input.filename(), "文件名", 255);
        String hash = InputText.required(input.fileSha256(), "原文件摘要", 64);
        if (!hash.matches("[0-9a-f]{64}")) { throw InputText.invalid("原文件摘要须为小写 SHA-256"); }
        String software = InputText.required(input.sourceSoftware(), "来源软件", 200);
        String section = InputText.required(input.sourceSection(), "来源分区", 255);
        var headers = new ArrayList<Field>();
        headers.add(field("PROGRAMID", software));
        if (input.sourceVersion() != null) { headers.add(field("PROGRAMVERSION", input.sourceVersion())); }
        headers.add(field("场次日期", input.eventDate().toString()));
        headers.add(field("活动名称", name));
        headers.add(field("来源分区", section));
        headers.add(field("确认我方呼号不一致", input.acknowledgeStationMismatch() ? "是" : "否"));
        appendSource(headers, input.sourceMetadata());
        if (input.records() == null || input.records().isEmpty()) {
            throw InputText.invalid("请至少选择一条通联");
        }
        var rows = new ArrayList<Mapping>();
        var numbers = new HashSet<Integer>();
        for (Row row : input.records()) {
            if (row == null || row.sourceRow() < 1) { throw InputText.invalid("须提供正整数来源行号"); }
            if (!numbers.add(row.sourceRow())) { throw InputText.invalid("来源行号重复：" + row.sourceRow()); }
            try {
                rows.add(map(row, section, station, input.acknowledgeStationMismatch()));
            } catch (ResponseStatusException invalid) {
                throw InputText.invalid("原始第 " + row.sourceRow() + " 行：" + invalid.getReason());
            }
        }
        // A session key prevents replacement even when the operator changes the file or selection.
        String key = RequestIdentity.digest("structured", callsignId, input.eventDate().toString(), name);
        // A callsign correction can require fresh acknowledgement without changing the selected data.
        String digest = RequestIdentity.digest(key, activityId, filename, hash, software, input.sourceVersion(),
            section, JSON.writeValueAsString(input.sourceMetadata()), JSON.writeValueAsString(input.records()));
        return new StructuredImport(ImportFiles.name("import", key), digest, callsignId, activityId, name,
            filename, hash, software, List.copyOf(headers), List.copyOf(rows));
    }

    private static Mapping map(Row row, String section, String station, boolean acknowledged) {
        var details = new LinkedHashMap<String, String>();
        details.put("operator", row.operator());
        details.put("freqRx", row.freqRx());
        details.put("propMode", row.propMode());
        var fields = QsoInput.validateHistorical(new Fields(row,
            JSON.convertValue(details, QsoDetails.Input.class))).withDerivedBands();
        if (QsoService.candidateKey(fields) == null) {
            throw InputText.invalid("须提供双方呼号、UTC 日期和开始时间以便查重");
        }
        String subject = Objects.requireNonNullElse(CallsignSubject.suggestion(fields.stationCallsign()),
            fields.stationCallsign());
        if (!acknowledged && !station.equalsIgnoreCase(subject)) {
            throw InputText.invalid("我方实际呼号与目标呼号实例不一致，请再次确认");
        }
        var source = new ArrayList<Field>();
        source.add(field("工作表", section));
        source.add(field("原始行号", Integer.toString(row.sourceRow())));
        if (row.sourceSequence() != null) { source.add(field("原始序号", row.sourceSequence())); }
        appendSource(source, row.sourceFields());
        if (row.warnings() != null) {
            for (String warning : row.warnings()) {
                source.add(field("提示", InputText.required(warning, "来源提示", 2000)));
            }
        }
        return new Mapping(fields, List.of(), QsoInput.missingRequiredFields(fields), source, List.of());
    }

    private static void appendSource(List<Field> result, Map<String, String> fields) {
        if (fields == null) { return; }
        fields.forEach((name, value) -> {
            if (name == null || name.isBlank() || value == null) {
                throw InputText.invalid("来源字段须包含名称和原文");
            }
            result.add(field(name, value));
        });
    }

    private static Field field(String name, String value) {
        return new Field(name, value, null, Map.of());
    }

    private record Fields(Row row, QsoDetails.Input details) implements QsoInput.Fields {
        public String qsoDate() { return row.qsoDate() == null ? null : row.qsoDate().toString(); }
        public String timeOn() { return row.timeOn(); }
        public String stationCallsign() { return row.stationCallsign(); }
        public String call() { return row.call(); }
        public String callSubject() { return row.callSubject(); }
        public String mode() { return row.mode(); }
        public String freq() { return row.freq(); }
        public String qth() { return row.qth(); }
        public String rig() { return row.rig(); }
        public String antenna() { return row.antenna(); }
        public String rxPwr() { return row.rxPwr(); }
        public String band() { return null; }
        public String myCity() { return null; }
        public String myGridsquare() { return null; }
        public String address() { return null; }
        public String gridsquare() { return null; }
        public String myRig() { return null; }
        public String myAntenna() { return null; }
        public String myFeedline() { return null; }
        public String txPwr() { return null; }
        public String feedline() { return null; }
    }
}
