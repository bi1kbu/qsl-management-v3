package com.bi1kbu.qsl.spi;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.pf4j.ExtensionPoint;
import reactor.core.publisher.Mono;

/** Same-site structured imports. Authority always comes from the current Reactor identity. */
public interface QsoImportService extends ExtensionPoint {
    Mono<List<Target>> listImportTargets();

    Mono<Activities> listActivities(String callsignId, String query, int page, int size);

    /** Called only after the operator reviews the source, exact selection and destination. */
    Mono<Result> submitConfirmed(Submission input);

    record Target(String callsignId, String callsign) { }
    record ActivityChoice(String id, String name) { }
    record Activities(List<ActivityChoice> items, int page, int size, long total) { }

    /** Null activityId means create a regular activity. Otherwise check the reviewed name. */
    record Submission(String callsignId, String activityId, String activityName,
                      LocalDate eventDate, boolean acknowledgeStationMismatch,
                      String sourceSoftware, String sourceVersion, String filename, String fileSha256,
                      String sourceSection, Map<String, String> sourceMetadata, List<Row> records) { }

    /** Source row numbers are for traceability only. Times are UTC and retain their precision. */
    record Row(int sourceRow, String sourceSequence, LocalDate qsoDate, String timeOn,
               String stationCallsign, String call, String callSubject, String operator,
               String freq, String freqRx, String mode, String propMode, String qth,
               String rig, String antenna, String rxPwr, Map<String, String> sourceFields,
               List<String> warnings) { }

    record Result(String batchId, String callsignId, String state, int total, boolean reused) { }
}
