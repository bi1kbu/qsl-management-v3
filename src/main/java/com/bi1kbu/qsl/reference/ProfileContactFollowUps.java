package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.qso.QsoQuery;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.reference.ReferenceModels.ContactFollowUp;
import com.bi1kbu.qsl.reference.ReferenceModels.Page;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.HashSet;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Component
public class ProfileContactFollowUps {
    private final CallsignService callsigns;
    private final QsoService qsos;
    private final SharedProfileService profiles;

    public ProfileContactFollowUps(CallsignService callsigns, QsoService qsos, SharedProfileService profiles) {
        this.callsigns = callsigns;
        this.qsos = qsos;
        this.profiles = profiles;
    }

    public Mono<Page<ContactFollowUp>> list(Actor actor, String query, int page, int size) {
        if (page < 1 || size < 1 || size > 100) {
            return Mono.error(InputText.invalid("页码须大于 0，每页条数须为 1–100"));
        }
        String filter = QsoQuery.key(InputText.optional(query, "对方主体呼号", 64));
        return callsigns.list(actor).flatMap(visible -> Flux.fromIterable(visible.items())
                .concatMap(instance -> qsos.counterpartSubjects(actor, instance.callsignId(), filter))
                .collect(() -> new HashSet<String>(), HashSet::addAll)
                .flatMap(subjects -> profiles.contactFollowUps(actor, subjects, page, size)));
    }
}
