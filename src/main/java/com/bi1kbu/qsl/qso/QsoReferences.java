package com.bi1kbu.qsl.qso;

import com.bi1kbu.qsl.reference.EquipmentModel.Category;
import com.bi1kbu.qsl.reference.ReferenceContribution;
import com.bi1kbu.qsl.reference.ReferenceModels.EquipmentInput;
import com.bi1kbu.qsl.reference.ReferenceService;
import com.bi1kbu.qsl.reference.SharedProfile.Field;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/** Maps saved QSO facts to shared-data commands without exposing its private scope. */
@Component
public class QsoReferences {
    private final ReferenceService references;

    public QsoReferences(ReferenceService references) { this.references = references; }

    public QsoFields withSubject(QsoFields f) {
        if (f.call() == null) { return f; }
        return new QsoFields(f.qsoDate(), f.timeOn(), f.stationCallsign(), f.call(), f.mode(),
            f.band(), f.freq(), f.myCity(), f.myGridsquare(), f.qth(), f.address(), f.gridsquare(),
            CallsignSubject.resolve(f.call(), f.callSubject()), f.myRig(), f.myAntenna(), f.myFeedline(),
            f.txPwr(), f.rig(), f.antenna(), f.feedline(), f.rxPwr(), f.details(), f.txLevel(), f.rxLevel());
    }

    public Mono<ReferenceContribution> prepare(Qso previous, QsoFields fields, String command,
                                               String actor, Instant now) {
        List<ReferenceContribution.Equipment> retained = previous == null ? List.of()
            : previous.getEquipmentReferences().stream().map(item ->
                new ReferenceContribution.Equipment(item.category(),
                    value(previous.getSpec().fields(), item.category(), item.counterpart()),
                    item.modelId(), item.counterpart(), item.deletedMatch())).toList();
        var values = new LinkedHashMap<Field, String>();
        if (fields.qth() != null) { values.put(Field.QTH, fields.qth()); }
        if (fields.gridsquare() != null) { values.put(Field.GRID, fields.gridsquare()); }
        if (fields.rxPwr() != null) { values.put(Field.POWER, fields.rxPwr().toPlainString()); }
        return references.prepare(command, fields.callSubject(), actor, now, List.of(
            new EquipmentInput(Category.RIG, fields.myRig(), false),
            new EquipmentInput(Category.ANTENNA, fields.myAntenna(), false),
            new EquipmentInput(Category.FEEDLINE, fields.myFeedline(), false),
            new EquipmentInput(Category.RIG, fields.rig(), true),
            new EquipmentInput(Category.ANTENNA, fields.antenna(), true),
            new EquipmentInput(Category.FEEDLINE, fields.feedline(), true)), values, retained);
    }

    public void attach(Qso qso, ReferenceContribution contribution) {
        qso.setPendingReference(contribution);
        qso.setReferenceWarnings(List.of());
        qso.setEquipmentReferences(contribution.equipment().stream().map(item ->
            new Qso.EquipmentReference(item.category(), item.counterpart(), item.modelId(), item.deletedMatch())).toList());
    }

    public Mono<Qso> complete(Qso qso) {
        if (qso.getPendingReference() == null) { return Mono.just(qso); }
        return references.complete(qso.getPendingReference()).map(result -> {
            qso.setContactProfileId(result.profileId());
            qso.setReferenceWarnings(result.warnings());
            qso.setPendingReference(null);
            return qso;
        });
    }

    private static String value(QsoFields fields, Category category, boolean counterpart) {
        return switch (category) {
            case RIG -> counterpart ? fields.rig() : fields.myRig();
            case ANTENNA -> counterpart ? fields.antenna() : fields.myAntenna();
            case FEEDLINE -> counterpart ? fields.feedline() : fields.myFeedline();
        };
    }
}
