package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.application.ApplicationStationNotification.State;
import com.bi1kbu.qsl.backup.QslMaintenance;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.ExternalUrlSupplier;
import run.halo.app.notification.UserIdentity;

/** Only the approving invocation owns a send ticket. Reads, replay and restart cannot recreate it. */
@Component
public class ApplicationStationNotificationService {
    private static final Logger LOG = LoggerFactory.getLogger(ApplicationStationNotificationService.class);
    private final ReactiveExtensionClient client;
    private final ApplicationOperations operations;
    private final QslMaintenance maintenance;
    private final ApplicationStationMailGateway gateway;
    private final ApplicationNotificationAuthor authors;
    private final ExternalUrlSupplier urls;
    private final Clock clock;

    @Autowired
    public ApplicationStationNotificationService(ReactiveExtensionClient client, ApplicationOperations operations,
                                                QslMaintenance maintenance, ApplicationStationMailGateway gateway,
                                                ApplicationNotificationAuthor authors, ExternalUrlSupplier urls) {
        this(client, operations, maintenance, gateway, authors, urls, Clock.systemUTC());
    }

    ApplicationStationNotificationService(ReactiveExtensionClient client, ApplicationOperations operations,
                                          QslMaintenance maintenance, ApplicationStationMailGateway gateway,
                                          ApplicationNotificationAuthor authors, ExternalUrlSupplier urls, Clock clock) {
        this.client = client;
        this.operations = operations;
        this.maintenance = maintenance;
        this.gateway = gateway;
        this.authors = authors;
        this.urls = urls;
        this.clock = clock;
    }

    public static final class Attempt {
        private Ticket ticket;
    }
    private record Ticket(String applicationId, String eventId) { }
    private record Prepared(CardApplication application, ApplicationStationMailGateway.Notice notice, UserIdentity author) { }

    public Mono<CardApplication> complete(Function<Attempt, Mono<CardApplication>> business) {
        return maintenance.run(() -> Mono.defer(() -> {
            var attempt = new Attempt();
            return business.apply(attempt).flatMap(saved -> attempt.ticket == null ? Mono.just(saved)
                : send(attempt.ticket).defaultIfEmpty(saved));
        }));
    }

    /** Called before the same write that stores the automatic approval and its pending audit. */
    void plan(CardApplication application, boolean enabled, String stationEmail, Attempt attempt) {
        var audit = application.getPendingAudit();
        if (application.getStationNotification() != null || application.getState() != CardApplication.State.APPROVED
            || audit == null || !"AUTO_APPROVE".equals(audit.action())) {
            throw new IllegalStateException("Station notice must be planned with a new automatic approval");
        }
        String recipient = stationEmail == null || stationEmail.isBlank() ? null : stationEmail.strip();
        String skipped = !enabled ? "POLICY_DISABLED" : recipient == null ? "NO_STATION_EMAIL" : null;
        application.setStationNotification(new ApplicationStationNotification(audit.id(), recipient, audit.occurredAt(),
            skipped == null ? State.WAITING_BUSINESS : State.SKIPPED, null, skipped == null ? null : clock.instant(), skipped));
        if (skipped == null) {
            attempt.ticket = new Ticket(application.getMetadata().getName(), audit.id());
        }
    }

    private Mono<CardApplication> send(Ticket ticket) {
        return operations.run(() -> client.fetch(CardApplication.class, ticket.applicationId())
            .switchIfEmpty(Mono.error(new IllegalStateException("Station notification application no longer exists")))
            .flatMap(application -> {
                var notice = application.getStationNotification();
                if (notice == null || !ticket.eventId().equals(notice.eventId()) || notice.state() != State.WAITING_BUSINESS
                    || application.getState() != CardApplication.State.APPROVED && application.getState() != CardApplication.State.COMPLETED
                    || application.getPendingAudit() != null) {
                    return Mono.empty();
                }
                ApplicationStationMailGateway.Notice message;
                try { message = message(application, notice); }
                catch (RuntimeException error) {
                    return finish(application, State.FAILED, "CONSOLE_LINK_UNAVAILABLE")
                        .map(saved -> new Prepared(saved, null, null));
                }
                return authors.resolve(application.getSpec().callsignId()).materialize().flatMap(author -> {
                    if (!author.hasValue()) {
                        return finish(application, State.FAILED, "NOTIFICATION_AUTHOR_UNAVAILABLE")
                            .map(saved -> new Prepared(saved, null, null));
                    }
                    application.setStationNotification(notice.started(clock.instant()));
                    return operations.write(client.update(application)).map(saved -> new Prepared(saved, message, author.get()));
                });
            })).flatMap(prepared -> {
                if (prepared.notice() == null) { return Mono.just(prepared.application()); }
                return Mono.defer(() -> gateway.subscribe(ticket.applicationId(), prepared.application().getStationNotification().recipientEmail()))
                    .switchIfEmpty(Mono.error(new IllegalStateException("Station subscription returned no identity")))
                    .materialize().flatMap(subscription -> {
                        if (!subscription.hasValue()) { return result(ticket, State.FAILED, "HALO_SUBSCRIPTION_FAILED"); }
                        return Mono.defer(() -> gateway.submit(prepared.notice(), prepared.author()))
                            .switchIfEmpty(Mono.error(new IllegalStateException("Station notification returned no result")))
                            .materialize().flatMap(sent -> result(ticket,
                                sent.hasValue() ? State.SUBMITTED_TO_HALO : State.FAILED,
                                sent.hasValue() ? null : "HALO_SUBMISSION_FAILED"));
                    });
            }).onErrorResume(error -> {
                // Keep the durable intent or STARTED marker; only a started attempt has an unknown outcome.
                LOG.warn("Station approval notification result could not be confirmed (type={})", error.getClass().getSimpleName());
                return Mono.empty();
            });
    }

    private Mono<CardApplication> result(Ticket ticket, State state, String failure) {
        return operations.run(() -> client.fetch(CardApplication.class, ticket.applicationId())
            .switchIfEmpty(Mono.error(new IllegalStateException("Station notification application no longer exists")))
            .flatMap(application -> {
                var previous = application.getStationNotification();
                if (previous == null || !ticket.eventId().equals(previous.eventId()) || previous.state() != State.STARTED) {
                    return Mono.empty();
                }
                return finish(application, state, failure);
            }));
    }

    private Mono<CardApplication> finish(CardApplication application, State state, String failure) {
        application.setStationNotification(application.getStationNotification().finished(state, clock.instant(), failure));
        return operations.write(client.update(application));
    }

    private ApplicationStationMailGateway.Notice message(CardApplication application, ApplicationStationNotification notice) {
        var spec = application.getSpec();
        var type = spec.kind() == CardApplication.Kind.QSL ? ApplicationMailGateway.ApplicationType.PHYSICAL_QSL
            : ApplicationMailGateway.ApplicationType.ONLINE_EYEBALL;
        return new ApplicationStationMailGateway.Notice(application.getMetadata().getName(), spec.stationCallsign(), spec.call(),
            type, notice.approvedAt(), reviewLink(application));
    }

    private URI reviewLink(CardApplication application) {
        try {
            var raw = urls.getRaw();
            if (raw == null) { throw new IllegalArgumentException("No external URL"); }
            var base = raw.toURI();
            if (base.getHost() == null || base.getRawUserInfo() != null || base.getRawQuery() != null || base.getRawFragment() != null
                || !("http".equalsIgnoreCase(base.getScheme()) || "https".equalsIgnoreCase(base.getScheme()))) {
                throw new IllegalArgumentException("Invalid external URL");
            }
            String prefix = base.toASCIIString();
            if (!prefix.endsWith("/")) { prefix += "/"; }
            String module = application.getSpec().kind() == CardApplication.Kind.QSL ? "qsl-cards" : "qsl-eyeball";
            return URI.create(prefix + "console/" + module + "/applications/" + encode(application.getMetadata().getName())
                + "?callsignId=" + encode(application.getSpec().callsignId()));
        } catch (java.net.URISyntaxException error) { throw new IllegalArgumentException("Invalid external URL", error); }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
