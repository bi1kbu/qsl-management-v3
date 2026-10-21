package com.bi1kbu.qsl;

import com.bi1kbu.qsl.audit.DailyAudit;
import com.bi1kbu.qsl.callsign.Activity;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignGrant;
import com.bi1kbu.qsl.callsign.CallsignOperations;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardBatch;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.parcel.Parcel;
import com.bi1kbu.qsl.reference.Bureau;
import com.bi1kbu.qsl.reference.BureauService;
import com.bi1kbu.qsl.reference.EquipmentModel;
import com.bi1kbu.qsl.reference.EquipmentService;
import com.bi1kbu.qsl.reference.ReferenceOperations;
import com.bi1kbu.qsl.reference.ReferenceText;
import com.bi1kbu.qsl.reference.SharedProfile;
import java.util.Objects;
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
    private final ReferenceOperations referenceOperations;

    public QslPlugin(PluginContext context, SchemeManager schemes, CardOperations cardOperations,
                     CallsignOperations callsignOperations, QsoOperations qsoOperations,
                     ReferenceOperations referenceOperations) {
        super(context);
        this.schemes = schemes;
        this.cardOperations = cardOperations;
        this.callsignOperations = callsignOperations;
        this.qsoOperations = qsoOperations;
        this.referenceOperations = referenceOperations;
    }

    @Override
    public void start() {
        schemes.register(DailyAudit.class, indexes -> {
            indexes.add(IndexSpecs.<DailyAudit, String>single("spec.date", String.class)
                .indexFunc(day -> day.getSpec().date().toString()));
        });
        schemes.register(Bureau.class, indexes -> {
            indexes.add(IndexSpecs.<Bureau, String>single("search", String.class)
                .indexFunc(BureauService::search));
            indexes.add(IndexSpecs.<Bureau, String>single("enabled", String.class)
                .indexFunc(value -> Boolean.toString(value.getSpec().enabled())));
            indexes.add(IndexSpecs.<Bureau, String>single("deleted", String.class)
                .indexFunc(value -> Boolean.toString(value.getSpec().deleted())));
            indexes.add(IndexSpecs.<Bureau, String>single("auditPending", String.class)
                .indexFunc(value -> Boolean.toString(value.getPendingAudit() != null)));
        });
        schemes.register(EquipmentModel.class, indexes -> {
            indexes.add(IndexSpecs.<EquipmentModel, String>single("category", String.class)
                .indexFunc(model -> model.getSpec().category().name()));
            indexes.add(IndexSpecs.<EquipmentModel, String>single("review", String.class)
                .indexFunc(model -> model.getSpec().review().name()));
            indexes.add(IndexSpecs.<EquipmentModel, String>single("deleted", String.class)
                .indexFunc(model -> Boolean.toString(model.getSpec().deleted())));
            indexes.add(IndexSpecs.<EquipmentModel, String>single("proposal", String.class)
                .indexFunc(model -> Boolean.toString(model.getSpec().originalName() != null)));
            indexes.add(IndexSpecs.<EquipmentModel, String>single("search", String.class)
                .indexFunc(model -> ReferenceText.key(model.getSpec().name() + " "
                    + String.join(" ", model.getSpec().aliases()) + " "
                    + Objects.requireNonNullElse(model.getSpec().originalName(), ""))));
            indexes.add(IndexSpecs.<EquipmentModel, String>multi("matchKeys", String.class)
                .unique(true).indexFunc(EquipmentService::matchKeys));
            indexes.add(IndexSpecs.<EquipmentModel, String>single("proposalKey", String.class)
                .unique(true).indexFunc(model -> model.getSpec().originalName() == null ? null
                    : model.getSpec().category().name() + ":" + ReferenceText.key(model.getSpec().originalName())));
        });
        schemes.register(SharedProfile.class, indexes -> {
            indexes.add(IndexSpecs.<SharedProfile, String>single("subject", String.class)
                .unique(true).indexFunc(profile -> profile.getSpec().subject()));
            indexes.add(IndexSpecs.<SharedProfile, String>single("deleted", String.class)
                .indexFunc(profile -> Boolean.toString(profile.getSpec().deleted())));
            indexes.add(IndexSpecs.<SharedProfile, String>single("search", String.class)
                .indexFunc(profile -> ReferenceText.key(profile.getSpec().subject() + " "
                    + Objects.requireNonNullElse(profile.getSpec().note(), "") + " "
                    + Objects.requireNonNullElse(profile.getSpec().email(), ""))));
        });
        schemes.register(CallsignGrant.class, indexes -> {
            indexes.add(IndexSpecs.<CallsignGrant, String>single("spec.callsignId", String.class)
                .indexFunc(grant -> grant.getSpec().callsignId()));
            indexes.add(IndexSpecs.<CallsignGrant, String>single("spec.username", String.class)
                .indexFunc(grant -> grant.getSpec().username()));
        });
        schemes.register(CallsignInstance.class, indexes -> {
            indexes.add(IndexSpecs.<CallsignInstance, String>single("spec.ownerUsername", String.class)
                .indexFunc(instance -> instance.getSpec().ownerUsername()));
            indexes.add(IndexSpecs.<CallsignInstance, String>single("spec.ready", String.class)
                .indexFunc(instance -> Boolean.toString(instance.getSpec().ready())));
            indexes.add(IndexSpecs.<CallsignInstance, String>single("spec.blocked", String.class)
                .indexFunc(instance -> Boolean.toString(instance.getSpec().blocked())));
        });
        schemes.register(Activity.class, indexes -> {
            indexes.add(IndexSpecs.<Activity, String>single("spec.callsignId", String.class)
                .indexFunc(activity -> activity.getSpec().callsignId()));
            indexes.add(IndexSpecs.<Activity, String>single("search", String.class)
                .indexFunc(com.bi1kbu.qsl.callsign.ActivityService::search));
            indexes.add(IndexSpecs.<Activity, String>single("deleted", String.class)
                .indexFunc(activity -> Boolean.toString(activity.details().deleted())));
            indexes.add(IndexSpecs.<Activity, String>single("auditPending", String.class)
                .indexFunc(activity -> Boolean.toString(activity.getPendingAudit() != null)));
        });
        schemes.register(Qso.class, indexes -> {
            indexes.add(IndexSpecs.<Qso, String>single("spec.callsignId", String.class)
                .indexFunc(qso -> qso.getSpec().callsignId()));
            indexes.add(IndexSpecs.<Qso, String>single("auditPending", String.class)
                .indexFunc(qso -> Boolean.toString(qso.getPendingAudit() != null)));
            indexes.add(IndexSpecs.<Qso, String>single("referencePending", String.class)
                .indexFunc(qso -> Boolean.toString(qso.getPendingReference() != null)));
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
        referenceOperations.indexesReady();
    }

    @Override
    public void stop() {
        cardOperations.indexesStopped();
        callsignOperations.indexesStopped();
        qsoOperations.indexesStopped();
        referenceOperations.indexesStopped();
        schemes.unregister(schemes.get(Parcel.class));
        schemes.unregister(schemes.get(Card.class));
        schemes.unregister(schemes.get(DailyAudit.class));
        schemes.unregister(schemes.get(CardBatch.class));
        schemes.unregister(schemes.get(CardDesign.class));
        schemes.unregister(schemes.get(Qso.class));
        schemes.unregister(schemes.get(Bureau.class));
        schemes.unregister(schemes.get(SharedProfile.class));
        schemes.unregister(schemes.get(EquipmentModel.class));
        schemes.unregister(schemes.get(Activity.class));
        schemes.unregister(schemes.get(CallsignInstance.class));
        schemes.unregister(schemes.get(CallsignGrant.class));
    }
}
