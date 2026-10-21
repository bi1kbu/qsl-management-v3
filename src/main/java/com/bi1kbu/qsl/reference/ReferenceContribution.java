package com.bi1kbu.qsl.reference;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Frozen at QSO save: later model adoption must never turn an unknown into past usage. */
public record ReferenceContribution(String id, String subject, String actor, Instant occurredAt,
                                    List<Equipment> equipment, Map<SharedProfile.Field, String> values) {
    public ReferenceContribution {
        equipment = List.copyOf(equipment);
        values = Map.copyOf(values);
    }

    public record Equipment(EquipmentModel.Category category, String value,
                            String modelId, boolean counterpart, boolean deletedMatch) { }
}
