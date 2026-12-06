package com.bi1kbu.qsl.application;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.application.CardApplication.Kind;
import com.bi1kbu.qsl.application.CardApplication.Selection;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoOperations;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Reads a request's choices without reserving or creating any physical card. */
@Component
public class ApplicationSelectionReader {
    private final ReactiveExtensionClient client;
    private final QsoOperations qsos;

    public ApplicationSelectionReader(ReactiveExtensionClient client, QsoOperations qsos) {
        this.client = client;
        this.qsos = qsos;
    }

    public Mono<List<Selection>> read(String callsignId, ApplicationSubmission input) {
        return read(callsignId, input, Map.of());
    }

    /** The public resolver's revisions are rechecked inside this QSO gate, never silently replaced. */
    Mono<List<Selection>> read(String callsignId, ApplicationSubmission input, Map<String, String> expectedRevisions) {
        // The submission caller holds CardOperations through the later reservation write.
        return qsos.run(() -> {
            String subject = input.kind() == Kind.QSL ? ApplicationSubmission.requiredSubject(input.call()) : null;
            return Flux.fromIterable(input.selections())
                .concatMap(choice -> design(callsignId, input.kind(), choice.designId()).flatMap(design -> {
                    var spec = design.getSpec();
                    if (input.kind() == Kind.EYEBALL) {
                        return Mono.just(new Selection(null, null, null, choice.designId(), spec.name(), spec.designVersion()));
                    }
                    return qso(callsignId, subject, choice.qsoId()).map(qso -> {
                        if (!expectedRevisions.isEmpty()
                            && !java.util.Objects.equals(expectedRevisions.get(choice.qsoId()), qso.getBusinessRevision())) {
                            throw unavailable("所选通联已变化，请刷新查询结果后重新选择");
                        }
                        return new Selection(choice.qsoId(), qso.getBusinessRevision(),
                            PublicQsoFields.from(qso.getSpec().fields()), choice.designId(), spec.name(), spec.designVersion());
                    });
                })).collectList();
        });
    }

    record Resolved(ApplicationSubmission command, Map<String, String> revisions) { }

    /** Caller holds Application then Card operations; release this QSO gate before the normal read takes it again. */
    Mono<Resolved> resolvePublic(String scope, PublicModels.Submission input) {
        return qsos.run(() -> {
            String subject = input.kind() == Kind.QSL ? ApplicationSubmission.requiredSubject(input.call()) : null;
            Set<String> requestedDesigns = input.selections().stream().map(PublicModels.Selection::designRef)
                .collect(Collectors.toSet());
            var designs = client.listAll(CardDesign.class, ListOptions.builder()
                    .andQuery(equal("spec.callsignId", scope)).andQuery(equal("deleted", "false")).build(), Sort.unsorted())
                .filter(design -> requestedDesigns.contains(PublicReferences.design(scope, design.getMetadata().getName())))
                .collect(HashMap<String, String>::new, (found, design) -> {
                    if (!scope.equals(design.getSpec().callsignId()) || design.getSpec().isDeleted()
                        || found.putIfAbsent(PublicReferences.design(scope, design.getMetadata().getName()),
                            design.getMetadata().getName()) != null) { throw inconsistent(); }
                });
            Set<String> requestedQsos = input.selections().stream().map(PublicModels.Selection::qsoRef)
                .filter(java.util.Objects::nonNull).collect(Collectors.toSet());
            Mono<Map<String, Qso>> foundQsos = input.kind() == Kind.EYEBALL ? Mono.just(Map.of())
                : client.listAll(Qso.class, ListOptions.builder().andQuery(equal("spec.callsignId", scope))
                        .andQuery(equal("callSubject", subject)).andQuery(equal("deleted", "false")).build(), Sort.unsorted())
                    .filter(qso -> requestedQsos.contains(PublicReferences.qso(scope, qso.getMetadata().getName(),
                        qso.getBusinessRevision())))
                    .collect(() -> (Map<String, Qso>) new HashMap<String, Qso>(), (found, qso) -> {
                        if (!scope.equals(qso.getSpec().callsignId()) || qso.getDeleted()
                            || !subject.equals(CallsignSubject.recorded(qso.getSpec().fields()))
                            || found.putIfAbsent(PublicReferences.qso(scope, qso.getMetadata().getName(),
                                qso.getBusinessRevision()), qso) != null) { throw inconsistent(); }
                    });
            return Mono.zip(designs, foundQsos).map(found -> {
                var revisions = new HashMap<String, String>();
                var choices = input.selections().stream().map(choice -> {
                    String design = found.getT1().get(choice.designRef());
                    Qso qso = choice.qsoRef() == null ? null : found.getT2().get(choice.qsoRef());
                    if (design == null || input.kind() == Kind.QSL && qso == null) {
                        throw unavailable("所选通联或卡款已变化，请刷新后重新选择");
                    }
                    String qsoId = qso == null ? null : qso.getMetadata().getName();
                    if (qso != null) { revisions.put(qsoId, qso.getBusinessRevision()); }
                    return new ApplicationSubmission.Selection(qsoId, design);
                }).toList();
                return new Resolved(input.command(choices), Map.copyOf(revisions));
            });
        });
    }

    private static ResponseStatusException inconsistent() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "暂时无法读取申请选项，请稍后重试");
    }

    private Mono<CardDesign> design(String callsignId, Kind kind, String id) {
        return client.fetch(CardDesign.class, id).filter(design -> {
            var s = design.getSpec();
            var required = kind == Kind.EYEBALL ? Card.Type.EYEBALL_ONLINE : Card.Type.QSL;
            return callsignId.equals(s.callsignId()) && s.isEnabled() && !s.isDeleted()
                && design.getPendingAudit() == null
                && s.usages().allows(required);
        }).switchIfEmpty(Mono.error(unavailable("所选卡款当前不可用于此申请，请刷新后重新选择")));
    }

    private Mono<Qso> qso(String callsignId, String subject, String id) {
        return client.fetch(Qso.class, id).filter(qso -> callsignId.equals(qso.getSpec().callsignId())
                && !qso.getDeleted() && !qso.getCardSuppressed() && qso.getPendingAudit() == null && qso.getPendingReference() == null
                && subject.equals(CallsignSubject.recorded(qso.getSpec().fields()))
                && StringUtils.hasText(qso.getSpec().fields().call())
                && StringUtils.hasText(qso.getSpec().fields().stationCallsign()))
            .switchIfEmpty(Mono.error(unavailable("所选通联当前不可申请，请刷新查询结果")))
            .flatMap(qso -> client.listAll(Card.class, ListOptions.builder()
                    .andQuery(equal("spec.callsignId", callsignId))
                    .andQuery(equal("spec.currentQsoIds", id)).build(), Sort.unsorted()).hasElements()
                .flatMap(occupied -> occupied ? Mono.error(unavailable("所选通联已有有效卡片，不能重复申请"))
                    : Mono.just(qso)));
    }

    private static ResponseStatusException unavailable(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
