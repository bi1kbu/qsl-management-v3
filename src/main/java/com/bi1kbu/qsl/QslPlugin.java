package com.bi1kbu.qsl;

import com.bi1kbu.qsl.audit.DailyAudit;
import com.bi1kbu.qsl.callsign.Activity;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignOperations;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardBatch;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.parcel.Parcel;
import org.springframework.stereotype.Component;
import run.halo.app.extension.SchemeManager;
import run.halo.app.extension.index.IndexSpecs;
import run.halo.app.plugin.BasePlugin;
import run.halo.app.plugin.PluginContext;

@Component
public class QslPlugin extends BasePlugin {
    private final SchemeManager schemes;
    private final CardOperations cardOperations;
    private final CallsignOperations callsignOperations;
    private final QsoOperations qsoOperations;

    public QslPlugin(PluginContext context, SchemeManager schemes, CardOperations cardOperations,
                     CallsignOperations callsignOperations, QsoOperations qsoOperations) {
        super(context);
        this.schemes = schemes;
        this.cardOperations = cardOperations;
        this.callsignOperations = callsignOperations;
        this.qsoOperations = qsoOperations;
    }

    @Override
    public void start() {
        schemes.register(DailyAudit.class);
        schemes.register(CallsignInstance.class, indexes -> {
            indexes.add(IndexSpecs.<CallsignInstance, String>single("spec.ownerUsername", String.class)
                .indexFunc(instance -> instance.getSpec().ownerUsername()));
            indexes.add(IndexSpecs.<CallsignInstance, String>single("spec.ready", String.class)
                .indexFunc(instance -> Boolean.toString(instance.getSpec().ready())));
            indexes.add(IndexSpecs.<CallsignInstance, String>single("spec.blocked", String.class)
                .indexFunc(instance -> Boolean.toString(instance.getSpec().blocked())));
        });
        schemes.register(Activity.class, indexes -> indexes.add(
            IndexSpecs.<Activity, String>single("spec.callsignId", String.class)
                .indexFunc(activity -> activity.getSpec().callsignId())));
        schemes.register(Qso.class, indexes -> {
            indexes.add(IndexSpecs.<Qso, String>single("spec.callsignId", String.class)
                .indexFunc(qso -> qso.getSpec().callsignId()));
            indexes.add(IndexSpecs.<Qso, String>single("auditPending", String.class)
                .indexFunc(qso -> Boolean.toString(qso.getPendingAudit() != null)));
        });
        schemes.register(CardDesign.class, indexes -> {
            indexes.add(IndexSpecs.<CardDesign, String>single("spec.callsignId", String.class)
                .indexFunc(design -> design.getSpec().callsignId()));
            indexes.add(IndexSpecs.<CardDesign, String>single("auditPending", String.class)
                .indexFunc(design -> Boolean.toString(design.getPendingAudit() != null)));
        });
        schemes.register(CardBatch.class, indexes -> {
            indexes.add(IndexSpecs.<CardBatch, String>single("spec.callsignId", String.class)
                .indexFunc(batch -> batch.getSpec().callsignId()));
            indexes.add(IndexSpecs.<CardBatch, String>single("spec.cardDesignId", String.class)
                .indexFunc(batch -> batch.getSpec().cardDesignId()));
            indexes.add(IndexSpecs.<CardBatch, String>single("auditPending", String.class)
                .indexFunc(batch -> Boolean.toString(batch.getPendingAudit() != null)));
        });
        schemes.register(Card.class, indexes -> {
            indexes.add(IndexSpecs.<Card, String>single("auditPending", String.class)
                .indexFunc(card -> Boolean.toString(card.getPendingAudit() != null)));
            indexes.add(IndexSpecs.<Card, String>single("spec.callsignId", String.class)
                .indexFunc(card -> card.getSpec().callsignId()));
            indexes.add(IndexSpecs.<Card, String>single("spec.batchId", String.class)
                .indexFunc(card -> card.getSpec().batchId()));
            indexes.add(IndexSpecs.<Card, String>single("spec.released", String.class)
                .indexFunc(card -> Boolean.toString(card.getSpec().released())));
            indexes.add(IndexSpecs.<Card, String>single("spec.deleted", String.class)
                .indexFunc(card -> Boolean.toString(card.getSpec().deleted())));
            indexes.add(IndexSpecs.<Card, String>multi("spec.currentQsoIds", String.class)
                .unique(true).indexFunc(card -> card.getSpec().currentQsoIds()));
        });
        schemes.register(Parcel.class, indexes -> {
            indexes.add(IndexSpecs.<Parcel, String>single("operationPending", String.class)
                .indexFunc(parcel -> Boolean.toString(parcel.getPendingAudit() != null || parcel.returnPending())));
            indexes.add(IndexSpecs.<Parcel, String>multi("relatedCardIds", String.class)
                .unique(true).indexFunc(Parcel::relatedCardIds));
            indexes.add(IndexSpecs.<Parcel, String>single("spec.callsignId", String.class)
                .indexFunc(parcel -> parcel.getSpec().callsignId()));
            indexes.add(IndexSpecs.<Parcel, String>multi("spec.currentCardIds", String.class)
                .unique(true).indexFunc(parcel -> parcel.getSpec().currentCardIds()));
            indexes.add(IndexSpecs.<Parcel, String>single("auditPending", String.class)
                .indexFunc(parcel -> Boolean.toString(parcel.getPendingAudit() != null)));
        });
        // Scheme registration synchronously rebuilds each index in Halo 2.23.2.
        cardOperations.indexesReady();
        callsignOperations.indexesReady();
        qsoOperations.indexesReady();
    }

    @Override
    public void stop() {
        cardOperations.indexesStopped();
        callsignOperations.indexesStopped();
        qsoOperations.indexesStopped();
        schemes.unregister(schemes.get(Parcel.class));
        schemes.unregister(schemes.get(Card.class));
        schemes.unregister(schemes.get(DailyAudit.class));
        schemes.unregister(schemes.get(CardBatch.class));
        schemes.unregister(schemes.get(CardDesign.class));
        schemes.unregister(schemes.get(Qso.class));
        schemes.unregister(schemes.get(Activity.class));
        schemes.unregister(schemes.get(CallsignInstance.class));
    }
}
