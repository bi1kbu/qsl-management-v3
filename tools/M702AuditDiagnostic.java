import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.DailyAudit;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import run.halo.app.infra.utils.JsonUtils;

/** Offline diagnostic only: no Extension client, database connection or business writes. */
public class M702AuditDiagnostic {
    private static volatile long consumed;

    private static double[] round(byte[] input) throws Exception {
        long start = System.nanoTime();
        var day = JsonUtils.mapper().readValue(input, DailyAudit.class);
        long read = System.nanoTime();
        if (day.getSpec().entries().stream().anyMatch(event -> event.id().equals("diagnostic-new-event"))) {
            throw new IllegalStateException("Unexpected diagnostic event in source snapshot");
        }
        var entries = new ArrayList<>(day.getSpec().entries());
        var sample = entries.getLast();
        entries.add(new AuditEvent("diagnostic-new-event", sample.occurredAt(), sample.actor(),
            sample.callsignId(), sample.resource(), sample.objectId(), sample.action(),
            sample.changes(), sample.recordedAt()));
        day.setSpec(new DailyAudit.Spec(day.getSpec().date(), entries));
        consumed += day.getSpec().occurrenceFrom().length() + day.getSpec().occurrenceTo().length();
        long copy = System.nanoTime();
        byte[] output = JsonUtils.objectToJson(day).getBytes(StandardCharsets.UTF_8);
        consumed += output.length;
        long end = System.nanoTime();
        return new double[] {(read - start) / 1e6, (copy - read) / 1e6, (end - copy) / 1e6, (end - start) / 1e6};
    }

    private static Map<String, Double> stats(List<double[]> rows, int field) {
        double[] values = rows.stream().mapToDouble(row -> row[field]).sorted().toArray();
        return Map.of("medianMs", values[values.length / 2],
            "p95Ms", values[(int) Math.ceil(values.length * .95) - 1], "maxMs", values[values.length - 1]);
    }

    public static void main(String[] args) throws Exception {
        var source = JsonUtils.jsonToObject(Files.readString(Path.of(args[0]), StandardCharsets.UTF_8), DailyAudit.class);
        var sizes = new ArrayList<>(Arrays.asList(64, 256, 512, 1024, 2041, source.getSpec().entries().size()));
        var inputs = new LinkedHashMap<Integer, byte[]>();
        var observations = new LinkedHashMap<Integer, List<double[]>>();
        for (int size : sizes) {
            var slice = new DailyAudit();
            slice.setMetadata(source.getMetadata());
            slice.setSpec(new DailyAudit.Spec(source.getSpec().date(), source.getSpec().entries().subList(0, size)));
            byte[] bytes = JsonUtils.objectToJson(slice).getBytes(StandardCharsets.UTF_8);
            inputs.put(size, bytes);
            observations.put(size, new ArrayList<>());
            for (int warmup = 0; warmup < 15; warmup++) round(bytes);
        }
        var random = new Random(702);
        for (int repetition = 0; repetition < 31; repetition++) {
            Collections.shuffle(sizes, random);
            for (int size : sizes) observations.get(size).add(round(inputs.get(size)));
        }
        var results = new ArrayList<Map<String, Object>>();
        for (var entry : inputs.entrySet()) {
            var rows = observations.get(entry.getKey());
            results.add(Map.of("events", entry.getKey(), "inputBytes", entry.getValue().length,
                "samples", rows.size(), "deserialize", stats(rows, 0), "copyAndDateIndexes", stats(rows, 1),
                "serializeUtf8", stats(rows, 2), "total", stats(rows, 3)));
        }
        System.out.println("M702_RESULT=" + JsonUtils.objectToJson(Map.of("results", results,
            "processors", Runtime.getRuntime().availableProcessors(), "maxHeapBytes", Runtime.getRuntime().maxMemory(),
            "javaVersion", System.getProperty("java.version"), "vm", System.getProperty("java.vm.name"),
            "warmupsPerSize", 15, "shuffleSeed", 702, "consumed", consumed,
            "scope", "Offline typed deserialize/copy/date-index/serialize; excludes database, HTTP and Halo scheduling")));
    }
}
