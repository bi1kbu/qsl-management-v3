package com.bi1kbu.qsl.callsign;

import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.application.ApplicationOperations;
import com.bi1kbu.qsl.application.ApplicationSiteSettingsService;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** 公开地图只投影网格聚合；卡片快照、通信资料和内部编号均不进入响应。 */
@Component
public class GridMapQueryService {
    private final ReactiveExtensionClient client;
    private final CallsignOperations callsigns;
    private final ApplicationOperations applications;
    private final QsoOperations qsos;
    private final ApplicationSiteSettingsService site;

    public GridMapQueryService(ReactiveExtensionClient client, CallsignOperations callsigns,
                               ApplicationOperations applications, QsoOperations qsos,
                               ApplicationSiteSettingsService site) {
        this.client = client;
        this.callsigns = callsigns;
        this.applications = applications;
        this.qsos = qsos;
        this.site = site;
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record View(int schemaVersion, String scope, String callsign, String homeGrid,
                       boolean showCallsigns, int totalGrids, long totalRecords, List<Cell> items) { }
    public record Cell(String grid, long count, List<String> callSigns) { }

    public Mono<View> query(String selector) {
        // 顺序与现有申请查询一致；实例和QSO索引有未知写入时，不发布不确定的聚合。
        return applications.run(() -> callsigns.run(() -> qsos.run(() -> {
            String requested = InputText.optional(selector, "地图呼号", 64);
            if (requested != null && (requested.contains("/") || requested.chars().anyMatch(Character::isISOControl))) {
                throw InputText.invalid("地图呼号格式无效");
            }
            return "all".equalsIgnoreCase(requested) ? all() : single(requested);
        })));
    }

    private Mono<View> single(String requested) {
        Mono<CallsignInstance> resolved = requested == null
            ? site.resolveWithinOperation(null).flatMap(id -> client.fetch(CallsignInstance.class, id))
            : instances().filter(value -> CallsignProfile.mainCallsignKey(value.getSpec().callsign())
                    .equals(CallsignProfile.mainCallsignKey(requested)))
                .take(2).collectList().flatMap(matches -> matches.size() > 1
                    ? Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "主呼号对应多个实例，请管理员核对"))
                    : Mono.justOrEmpty(matches.isEmpty() ? null : matches.getFirst()));
        return resolved.switchIfEmpty(Mono.error(notOpen())).flatMap(value -> {
            if (!value.getSpec().ready() || value.getSpec().blocked() || value.getPendingAudit() != null
                || value.getMetadata().getDeletionTimestamp() != null || !GridMapSettingsService.enabled(value)) {
                return Mono.error(notOpen());
            }
            String home = value.getProfile() == null ? null : fourCharacterGrid(value.getProfile().grid());
            return aggregate(Set.of(value.getMetadata().getName()), "INSTANCE", value.getSpec().callsign(), home, true);
        });
    }

    private Mono<View> all() {
        return site.gridMapShowsCallsignsWithinOperation().flatMap(show -> instances()
            .filter(value -> value.getSpec().ready())
            // 全站统计独立公开：实例地图开关和封锁状态不参与过滤。
            .map(value -> value.getMetadata().getName()).collect(Collectors.toSet())
            .flatMap(ids -> aggregate(ids, "ALL", null, null, show)));
    }

    private Flux<CallsignInstance> instances() {
        return client.listAll(CallsignInstance.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(value -> value.getMetadata().getDeletionTimestamp() == null);
    }

    private Mono<View> aggregate(Set<String> instanceIds, String scope, String callsign, String home, boolean show) {
        if (instanceIds.isEmpty()) { return Mono.just(new View(1, scope, callsign, home, show, 0, 0, List.of())); }
        var options = ListOptions.builder().andQuery(in("spec.callsignId", instanceIds))
            .andQuery(equal("deleted", "false")).build();
        return client.listAll(Qso.class, options, Sort.unsorted())
            .filter(value -> !value.getDeleted() && value.getMetadata().getDeletionTimestamp() == null
                && instanceIds.contains(value.getSpec().callsignId()))
            .collect(TreeMap<String, MutableCell>::new, (cells, value) -> {
                var fields = value.getSpec().fields();
                // 2.x地图把完整QTH网格串用于定位；迁移保留了该原文。
                // 仅独立网格缺项时沿用此读法，不从地点描述抽取、不改写日志或卡片。
                String locator = fields.gridsquare();
                if (locator == null || locator.isBlank()) { locator = fields.qth(); }
                String grid = fourCharacterGrid(locator);
                if (grid == null) { return; }
                var cell = cells.computeIfAbsent(grid, ignored -> new MutableCell());
                cell.count = Math.incrementExact(cell.count);
                if (show && fields.call() != null && !fields.call().isBlank()) {
                    cell.callsigns.add(fields.call().strip().toUpperCase(Locale.ROOT));
                }
            }).map(cells -> {
                var items = cells.entrySet().stream().map(entry -> new Cell(entry.getKey(), entry.getValue().count,
                    List.copyOf(entry.getValue().callsigns))).toList();
                long total = items.stream().mapToLong(Cell::count).reduce(0, Math::addExact);
                return new View(1, scope, callsign, home, show, items.size(), total, items);
            });
    }

    static String fourCharacterGrid(String value) {
        if (value == null) { return null; }
        String grid = value.strip().toUpperCase(Locale.ROOT);
        return grid.matches("[A-R]{2}[0-9]{2}([A-X]{2}([0-9]{2})?)?") ? grid.substring(0, 4) : null;
    }

    private static class MutableCell {
        long count;
        final TreeSet<String> callsigns = new TreeSet<>();
    }

    private static ResponseStatusException notOpen() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "该呼号地图暂未开放");
    }
}
