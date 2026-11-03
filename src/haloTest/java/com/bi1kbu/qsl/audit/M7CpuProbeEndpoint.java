package com.bi1kbu.qsl.audit;

import com.bi1kbu.qsl.security.AccessControl;
import jakarta.annotation.PreDestroy;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

/** Test JAR only; bounded in-memory sampling, without business writes or local-variable capture. */
@Component
public class M7CpuProbeEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final M7TimedQsoOperations qsoTimings;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "qsl-m702-cpu-sampler");
        thread.setDaemon(true);
        return thread;
    });
    private volatile Run run;

    public M7CpuProbeEndpoint(AccessControl access, M7TimedQsoOperations qsoTimings) {
        this.access = access;
        this.qsoTimings = qsoTimings;
    }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("console.api.qslm702cpu.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route().POST("/start", request -> allowed(request).then(Mono.fromSupplier(this::start))
                .flatMap(value -> ServerResponse.accepted().bodyValue(value)))
            .GET("/result", request -> allowed(request).then(Mono.fromSupplier(this::result))
                .flatMap(value -> ServerResponse.ok().bodyValue(value))).build();
    }

    private Mono<Void> allowed(ServerRequest request) {
        if (!"true".equals(System.getenv("QSL_M702_CPU_PROBE"))) {
            return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "CPU probe is disabled"));
        }
        return access.currentActor().flatMap(actor -> actor.superuser() ? Mono.empty()
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
    }

    private synchronized Map<String, Object> start() {
        if (run != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "One sample per process; retrieve the existing result");
        }
        run = new Run();
        qsoTimings.startWindow();
        executor.submit(() -> sample(run));
        return result();
    }

    private Map<String, Object> result() {
        Run current = run;
        if (current == null) { return Map.of("state", "IDLE"); }
        var result = new LinkedHashMap<String, Object>();
        result.put("id", current.id); result.put("state", current.state);
        result.put("startedAt", current.startedAt); result.put("maximumWindowSeconds", 180);
        result.put("intervalMillis", 1000); result.put("samples", List.copyOf(current.samples));
        result.put("qsoTimings", qsoTimings.snapshot());
        if (current.finishedAt != null) { result.put("finishedAt", current.finishedAt); }
        if (current.error != null) { result.put("error", current.error); }
        return result;
    }

    private void sample(Run current) {
        var threads = ManagementFactory.getThreadMXBean();
        boolean originallyEnabled = threads.isThreadCpuTimeEnabled();
        try {
            if (!threads.isThreadCpuTimeSupported()) { throw new IllegalStateException("Thread CPU time unsupported"); }
            if (!(ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os)) {
                throw new IllegalStateException("Process CPU time unsupported");
            }
            if (!originallyEnabled) { threads.setThreadCpuTimeEnabled(true); }
            long started = System.nanoTime();
            long deadline = started + 180_000_000_000L;
            long previousProcess = os.getProcessCpuTime();
            long previousAt = started;
            var previous = new HashMap<Long, Long>();
            for (long id : threads.getAllThreadIds()) { previous.put(id, threads.getThreadCpuTime(id)); }
            while (System.nanoTime() < deadline) {
                Thread.sleep(Math.max(1, Math.min(1000, (deadline - System.nanoTime()) / 1_000_000)));
                long now = System.nanoTime();
                if (now >= deadline) { break; }
                var deltas = new ArrayList<ThreadCpu>();
                var next = new HashMap<Long, Long>();
                for (long id : threads.getAllThreadIds()) {
                    long value = threads.getThreadCpuTime(id);
                    next.put(id, value);
                    Long old = previous.get(id);
                    if (id != Thread.currentThread().threadId() && old != null && old >= 0 && value >= old) {
                        deltas.add(new ThreadCpu(id, value - old));
                    }
                }
                deltas.sort(Comparator.comparingLong(ThreadCpu::nanos).reversed());
                var top = new ArrayList<Map<String, Object>>();
                for (ThreadCpu cpu : deltas.stream().filter(value -> value.nanos > 0).limit(8).toList()) {
                    ThreadInfo info = threads.getThreadInfo(cpu.id, 24);
                    if (info == null) { continue; } // The sampled thread may have exited since its CPU counter was read.
                    top.add(Map.of("name", info.getThreadName(), "state", info.getThreadState().name(),
                        "cpuNanos", cpu.nanos, "stack", java.util.Arrays.stream(info.getStackTrace())
                            .map(StackTraceElement::toString).toList()));
                }
                long process = os.getProcessCpuTime();
                var row = new LinkedHashMap<String, Object>();
                row.put("at", Instant.now()); row.put("elapsedSeconds", (now - started) / 1e9);
                row.put("intervalNanos", now - previousAt); row.put("processCpuNanos", process - previousProcess);
                row.put("observedJavaThreadCpuNanos", deltas.stream().mapToLong(ThreadCpu::nanos).sum());
                row.put("topThreads", top); row.put("heapUsedBytes", ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
                row.put("gc", ManagementFactory.getGarbageCollectorMXBeans().stream().map(gc ->
                    Map.of("name", gc.getName(), "count", gc.getCollectionCount(), "millis", gc.getCollectionTime())).toList());
                var compiler = ManagementFactory.getCompilationMXBean();
                if (compiler != null && compiler.isCompilationTimeMonitoringSupported()) {
                    row.put("compilationMillis", compiler.getTotalCompilationTime());
                }
                current.samples.add(row);
                previous = next; previousProcess = process; previousAt = now;
            }
            current.state = "COMPLETED";
        } catch (Exception error) {
            current.error = error.getClass().getName() + ": " + error.getMessage();
            current.state = "FAILED";
            if (error instanceof InterruptedException) { Thread.currentThread().interrupt(); }
        } finally {
            if (!originallyEnabled && threads.isThreadCpuTimeSupported()) { threads.setThreadCpuTimeEnabled(false); }
            current.finishedAt = Instant.now();
        }
    }

    @PreDestroy
    public void close() { executor.shutdownNow(); }

    private record ThreadCpu(long id, long nanos) { }

    private static final class Run {
        final String id = UUID.randomUUID().toString();
        final Instant startedAt = Instant.now();
        final ConcurrentLinkedQueue<Map<String, Object>> samples = new ConcurrentLinkedQueue<>();
        volatile String state = "RUNNING";
        volatile Instant finishedAt;
        volatile String error;
    }
}
