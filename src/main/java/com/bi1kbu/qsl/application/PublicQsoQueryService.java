package com.bi1kbu.qsl.application;

import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.TableOrder;
import org.springframework.data.domain.Sort;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardDesignOrdering;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoOperations;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

/** Public reads authorize the explicit entry first and project only the confirmed visitor fields. */
@Component
public class PublicQsoQueryService {
    private final ReactiveExtensionClient client;
    private final ApplicationOperations operations;
    private final ApplicationSettingsService settings;
    private final QsoOperations qsos;
    private final StockService stock;
    private final CardDesignOrdering ordering;
    private final CardImageService images;

    public PublicQsoQueryService(ReactiveExtensionClient client, ApplicationOperations operations,
                                 ApplicationSettingsService settings, QsoOperations qsos, StockService stock,
                                 CardDesignOrdering ordering, CardImageService images) {
        this.client = client;
        this.operations = operations;
        this.settings = settings;
        this.qsos = qsos;
        this.stock = stock;
        this.ordering = ordering;
        this.images = images;
    }

    public Mono<PublicModels.Qsos> query(String callsignId, String call, int page, int size) {
        return query(callsignId, call, page, size, null);
    }

    public Mono<PublicModels.Qsos> query(String callsignId, String call, int page, int size, String order) {
        return operations.run(() -> {
            String scope = InputText.required(callsignId, "实例编号", 128);
            String subject = ApplicationSubmission.requiredSubject(call);
            if (page < 1 || size < 1 || size > 100) { throw InputText.invalid("页码须大于0，每页条数须为1–100"); }
            return settings.openWithinOperation(scope, ApplicationSettingsService.Kind.QSL).then(qsos.run(() ->
                client.listBy(Qso.class, ListOptions.builder().andQuery(equal("spec.callsignId", scope))
                        .andQuery(equal("callSubject", subject)).andQuery(equal("deleted", "false")).build(),
                    PageRequestImpl.of(page, size, TableOrder.by("occurredAt", TableOrder.direction(order))))
                    .switchIfEmpty(Mono.error(unavailable("通联查询未返回结果")))
                    .flatMap(result -> page(scope, subject, result.getItems())
                        .map(items -> new PublicModels.Qsos(subject, items, page, size, result.getTotal())))));
        });
    }

    private Mono<List<PublicModels.Qso>> page(String scope, String call, List<Qso> values) {
        if (values.isEmpty()) { return Mono.just(List.of()); }
        var ids = new HashSet<String>();
        for (var qso : values) {
            if (!scope.equals(qso.getSpec().callsignId()) || qso.getDeleted()
                || !call.equals(CallsignSubject.recorded(qso.getSpec().fields()))
                || !ids.add(qso.getMetadata().getName())) { return Mono.error(unavailable("暂时无法查询通联，请稍后重试")); }
        }
        var keys = ids.stream().map(id -> CardApplication.qsoKey(scope, id)).collect(Collectors.toSet());
        var occupied = client.listAll(Card.class, ListOptions.builder().andQuery(equal("spec.callsignId", scope))
                .andQuery(in("spec.currentQsoIds", ids.stream().sorted().toList())).build(), Sort.unsorted())
            .collect(HashSet<String>::new, (found, card) -> {
                var current = card.currentQsoIds();
                if (!scope.equals(card.getSpec().callsignId()) || current.stream().noneMatch(ids::contains)) {
                    throw unavailable("暂时无法核对通联的发卡情况，请稍后重试");
                }
                current.stream().filter(ids::contains).forEach(found::add);
            });
        var reserved = client.listAll(CardApplication.class, ListOptions.builder()
                .andQuery(equal("spec.callsignId", scope))
                .andQuery(in("currentRequestKeys", keys.stream().sorted().toList())).build(), Sort.unsorted())
            .collect(HashSet<String>::new, (found, application) -> {
                var current = application.currentRequestKeys();
                if (!scope.equals(application.getSpec().callsignId()) || current.stream().noneMatch(keys::contains)) {
                    throw unavailable("暂时无法核对通联的申请情况，请稍后重试");
                }
                current.stream().filter(keys::contains).forEach(found::add);
            });
        return Mono.zip(occupied, reserved).map(found -> values.stream().map(qso -> {
            String id = qso.getMetadata().getName();
            String ref = PublicReferences.qso(scope, id, qso.getBusinessRevision());
            String reason = reason(qso, ref, found.getT1().contains(id),
                found.getT2().contains(CardApplication.qsoKey(scope, id)));
            return new PublicModels.Qso(ref, PublicQsoFields.from(qso.getSpec().fields()), reason == null, reason);
        }).toList());
    }

    private static String reason(Qso qso, String ref, boolean occupied, boolean reserved) {
        if (qso.getPendingAudit() != null || qso.getPendingReference() != null) { return "此通联资料正在核对，暂不可申请"; }
        if (qso.getCardSuppressed()) { return "此通联暂不发纸质卡，不接受纸质卡申请"; }
        if (ref == null) { return "此通联业务修订待核对，暂不可申请"; }
        var fields = qso.getSpec().fields();
        if (!StringUtils.hasText(fields.stationCallsign())) { return "此通联缺少我方完整呼号，暂不可申请"; }
        if (!StringUtils.hasText(fields.call())) { return "此通联缺少对方完整呼号，暂不可申请"; }
        if (occupied) { return "此通联已有有效卡片，不能重复申请"; }
        if (reserved) { return "此通联已有待审核或待办理的申请"; }
        return null;
    }

    public Mono<PublicModels.Designs> designs(String callsignId, CardApplication.Kind kind) {
        return operations.run(() -> {
            String scope = InputText.required(callsignId, "实例编号", 128);
            if (kind == null) { throw InputText.invalid("须明确申请类型"); }
            var usage = kind == CardApplication.Kind.QSL ? Card.Type.QSL : Card.Type.EYEBALL_ONLINE;
            var entry = kind == CardApplication.Kind.QSL ? ApplicationSettingsService.Kind.QSL
                : ApplicationSettingsService.Kind.EYEBALL;
            return settings.openWithinOperation(scope, entry).flatMapMany(open -> client.listAll(CardDesign.class,
                    ListOptions.builder().andQuery(equal("spec.callsignId", scope)).andQuery(equal("deleted", "false"))
                        .andQuery(equal("enabled", "true")).andQuery(equal("auditPending", "false"))
                        .andQuery(equal("usages", usage.name())).build(), Sort.unsorted()))
                .collectList().flatMap(values -> {
                    for (var design : values) {
                        var spec = design.getSpec();
                        if (!scope.equals(spec.callsignId()) || spec.isDeleted() || !spec.isEnabled()
                            || design.getPendingAudit() != null || !spec.usages().allows(usage)) {
                            return Mono.error(unavailable("暂时无法查询可选卡款，请稍后重试"));
                        }
                    }
                    return ordering.sort(values, scope);
                }).flatMapMany(Flux::fromIterable).concatMap(design -> stock.inventory(design).flatMap(inventory -> {
                    if (inventory.anomaly()) { return Mono.error(unavailable("卡款库存待核对，暂不可申请")); }
                    var spec = design.getSpec();
                    return images.view(design.displayImage()).map(image -> new PublicModels.Image(image.url(), image.unavailableReason()))
                        .map(image -> new PublicModels.Design(PublicReferences.design(scope, design.getMetadata().getName()),
                            spec.name(), spec.designVersion(), spec.effectiveQsoCapacity(), image, inventory.available()))
                        .defaultIfEmpty(new PublicModels.Design(PublicReferences.design(scope, design.getMetadata().getName()),
                            spec.name(), spec.designVersion(), spec.effectiveQsoCapacity(), null, inventory.available()));
                })).collectList().map(PublicModels.Designs::new);
        });
    }

    private static ResponseStatusException unavailable(String message) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message);
    }
}
