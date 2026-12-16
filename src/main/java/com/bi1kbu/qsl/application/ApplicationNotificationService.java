package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.application.ApplicationNotification.State;
import com.bi1kbu.qsl.application.ApplicationNotification.Subscription;
import com.bi1kbu.qsl.application.ApplicationNotification.SubscriptionState;
import com.bi1kbu.qsl.backup.QslMaintenance;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Signal;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.ExternalUrlSupplier;
import run.halo.app.notification.UserIdentity;

/** One inline attempt after business completion. There is no worker, retry API or historical scan. */
@Component
public class ApplicationNotificationService {
    private static final Logger LOG = LoggerFactory.getLogger(ApplicationNotificationService.class);
    private static final String PAGE_ROOT = "apis/api.qsl.halo.run/v1alpha1/";
    private final ReactiveExtensionClient client;
    private final ApplicationOperations operations;
    private final QslMaintenance maintenance;
    private final ApplicationMailGateway gateway;
    private final ApplicationNotificationAuthor authors;
    private final ExternalUrlSupplier urls;
    private final Clock clock;
    private volatile String session = java.util.UUID.randomUUID().toString();

    @Autowired
    public ApplicationNotificationService(ReactiveExtensionClient client, ApplicationOperations operations,
                                         QslMaintenance maintenance, ApplicationMailGateway gateway,
                                         ExternalUrlSupplier urls, ApplicationNotificationAuthor authors) {
        this(client, operations, maintenance, gateway, urls, authors, Clock.systemUTC());
    }

    ApplicationNotificationService(ReactiveExtensionClient client, ApplicationOperations operations,
                                   QslMaintenance maintenance, ApplicationMailGateway gateway,
                                   ExternalUrlSupplier urls, ApplicationNotificationAuthor authors, Clock clock) {
        this.client = client;
        this.operations = operations;
        this.maintenance = maintenance;
        this.gateway = gateway;
        this.urls = urls;
        this.authors = authors;
        this.clock = clock;
    }

    /** Restore calls this only after exclusive maintenance drains all running notification attempts. */
    public void resetSession() { session = java.util.UUID.randomUUID().toString(); }

    /** Tickets exist only in this business invocation; losing one never starts a recovery send. */
    public static final class Attempt {
        private final List<Ticket> tickets = new ArrayList<>();
    }
    private record Ticket(String applicationId, String eventId) { }
    private record Prepared(CardApplication application, ApplicationNotification event, ApplicationMailGateway.Notice notice, UserIdentity author) { }

    /** Business callbacks enter their usual gates. All Halo calls happen after those callbacks terminate. */
    public Mono<CardApplication> complete(Function<Attempt, Mono<CardApplication>> business) {
        return maintenance.run(() -> Mono.defer(() -> {
            var attempt = new Attempt();
            return Mono.defer(() -> business.apply(attempt)).materialize().flatMap(signal ->
                Flux.fromIterable(attempt.tickets).concatMap(this::send, 1).takeLast(1).singleOrEmpty()
                    .map(saved -> signal.hasValue() ? Signal.next(saved) : signal)
                    .defaultIfEmpty(signal)).dematerialize();
        }));
    }

    /** Called before the same write that stores the business event and its audit. */
    void plan(CardApplication application) {
        if (!application.publicAccessAvailable()) { return; }
        var audit = application.getPendingAudit();
        if (audit == null) { return; }
        var status = switch (audit.action()) {
            case "SUBMIT" -> ApplicationMailGateway.Status.ACCEPTED;
            case "APPROVE", "AUTO_APPROVE" -> ApplicationMailGateway.Status.APPROVED;
            case "REJECT", "SOURCE_CHANGED" -> ApplicationMailGateway.Status.REJECTED;
            case "REQUEST_CORRECTION" -> ApplicationMailGateway.Status.CORRECTION_REQUIRED;
            case "CORRECTION_EXPIRED" -> ApplicationMailGateway.Status.CORRECTION_EXPIRED;
            default -> null;
        };
        if (status == null || application.getNotifications().stream().anyMatch(value -> value.eventId().equals(audit.id()))) { return; }
        var notices = new ArrayList<ApplicationNotification>();
        for (var previous : application.getNotifications()) {
            notices.add(previous.state() == State.WAITING_BUSINESS
                ? previous.finished(State.SKIPPED, clock.instant(), "BUSINESS_SUPERSEDED") : previous);
        }
        String correctionId = status == ApplicationMailGateway.Status.CORRECTION_REQUIRED
            ? application.lastCorrection().id() : null;
        notices.add(new ApplicationNotification(audit.id(), session, status, audit.occurredAt(), correctionId,
            State.WAITING_BUSINESS, null, null, null));
        application.setNotifications(notices);
        if (status == ApplicationMailGateway.Status.ACCEPTED && application.getNotificationSubscription() == null) {
            application.setNotificationSubscription(new Subscription(SubscriptionState.NOT_STARTED, null, null, null));
        }
    }

    String waitingEvent(CardApplication application) {
        String auditId = application.getPendingAudit() == null ? null : application.getPendingAudit().id();
        return application.getNotifications().stream().filter(value -> value.state() == State.WAITING_BUSINESS)
            .filter(value -> value.eventId().equals(auditId)
                || value.status() == ApplicationMailGateway.Status.ACCEPTED && application.getPreparationPending())
            .map(ApplicationNotification::eventId).findFirst().orElse(null);
    }

    /** Called inside the business gate only when audit and optional bureau preparation both finished. */
    Mono<CardApplication> ready(CardApplication application, String eventId, Attempt attempt) {
        if (!application.publicAccessAvailable()) { return Mono.just(application); }
        if (eventId == null || application.getPendingAudit() != null || application.getPreparationPending()) {
            return Mono.just(application);
        }
        var event = find(application, eventId);
        if (event == null || event.state() != State.WAITING_BUSINESS) { return Mono.just(application); }
        if (!session.equals(event.originSession())) {
            replace(application, event.finished(State.SKIPPED, clock.instant(), "INTERRUPTED_NO_RETRY"));
            return operations.write(client.update(application));
        }
        replace(application, event.ready());
        return operations.write(client.update(application)).doOnNext(saved ->
            attempt.tickets.add(new Ticket(saved.getMetadata().getName(), eventId)));
    }

    private Mono<CardApplication> send(Ticket ticket) {
        return operations.run(() -> client.fetch(CardApplication.class, ticket.applicationId())
            .switchIfEmpty(Mono.error(new IllegalStateException("Notification application no longer exists")))
            .flatMap(application -> {
            if (!application.publicAccessAvailable()) { return Mono.empty(); }
            var event = find(application, ticket.eventId());
            if (event == null || event.state() != State.NOT_STARTED) { return Mono.empty(); }
            var subscription = application.getNotificationSubscription();
            boolean initial = event.status() == ApplicationMailGateway.Status.ACCEPTED;
            if (subscription == null || !initial && subscription.state() != SubscriptionState.SUBSCRIBED
                || initial && subscription.state() != SubscriptionState.NOT_STARTED) {
                replace(application, event.finished(State.SKIPPED, clock.instant(), "SUBSCRIPTION_NOT_CONFIRMED"));
                return operations.write(client.update(application)).map(saved -> new Prepared(saved, event, null, null));
            }
            ApplicationMailGateway.Notice notice;
            try { notice = notice(application, event); }
            catch (RuntimeException error) {
                replace(application, event.finished(State.FAILED, clock.instant(), "PUBLIC_LINK_UNAVAILABLE"));
                return operations.write(client.update(application)).map(saved -> new Prepared(saved, event, null, null));
            }
            return authors.resolve(application.getSpec().callsignId()).materialize().flatMap(author -> {
                if (!author.hasValue()) {
                    replace(application, event.finished(State.FAILED, clock.instant(), "NOTIFICATION_AUTHOR_UNAVAILABLE"));
                    return operations.write(client.update(application)).map(saved -> new Prepared(saved, event, null, null));
                }
                var now = clock.instant();
                replace(application, event.started(now));
                if (initial) {
                    application.setNotificationSubscription(new Subscription(SubscriptionState.STARTED, now, null, null));
                }
                return operations.write(client.update(application))
                    .map(saved -> new Prepared(saved, event, notice, author.get()));
            });
        })).flatMap(prepared -> {
            if (prepared.notice() == null) { return Mono.just(prepared.application()); }
            var application = prepared.application();
            boolean initial = prepared.event().status() == ApplicationMailGateway.Status.ACCEPTED;
            Mono<Boolean> subscribed = initial
                ? Mono.defer(() -> gateway.subscribeNewApplication(ticket.applicationId(), application.getSpec().email()))
                    .switchIfEmpty(Mono.error(new IllegalStateException("Subscription returned no identity")))
                    .materialize().flatMap(signal -> subscriptionResult(ticket, signal.hasValue()).thenReturn(signal.hasValue()))
                : Mono.just(true);
            return subscribed.flatMap(allowed -> {
                if (!allowed) { return result(ticket, State.SKIPPED, "SUBSCRIPTION_NOT_CONFIRMED"); }
                return Mono.defer(() -> gateway.submit(prepared.notice(), prepared.author()))
                    .switchIfEmpty(Mono.error(new IllegalStateException("Notification returned no result")))
                    .materialize().flatMap(signal -> result(ticket,
                        signal.hasValue() ? State.SUBMITTED_TO_HALO : State.FAILED,
                        signal.hasValue() ? null : "HALO_SUBMISSION_FAILED"));
            });
        }).onErrorResume(error -> {
            // A failed persistence acknowledgment leaves the durable STARTED/NOT_STARTED state untouched.
            LOG.warn("Application notification result could not be confirmed (type={})", error.getClass().getSimpleName());
            return Mono.empty();
        });
    }

    private Mono<Void> subscriptionResult(Ticket ticket, boolean success) {
        return operations.run(() -> client.fetch(CardApplication.class, ticket.applicationId())
            .switchIfEmpty(Mono.error(new IllegalStateException("Notification application no longer exists")))
            .flatMap(application -> {
            var previous = application.getNotificationSubscription();
            application.setNotificationSubscription(new Subscription(success ? SubscriptionState.SUBSCRIBED : SubscriptionState.FAILED,
                previous.startedAt(), clock.instant(), success ? null : "HALO_SUBSCRIPTION_FAILED"));
            return operations.write(client.update(application));
        })).then();
    }

    private Mono<CardApplication> result(Ticket ticket, State state, String failure) {
        return operations.run(() -> client.fetch(CardApplication.class, ticket.applicationId())
            .switchIfEmpty(Mono.error(new IllegalStateException("Notification application no longer exists")))
            .flatMap(application -> {
            var previous = find(application, ticket.eventId());
            if (previous == null || previous.state() != State.STARTED) { return Mono.empty(); }
            replace(application, previous.finished(state, clock.instant(), failure));
            return operations.write(client.update(application));
        }));
    }

    private ApplicationMailGateway.Notice notice(CardApplication application, ApplicationNotification event) {
        String id = application.getMetadata().getName();
        var spec = application.getSpec();
        var type = spec.kind() == CardApplication.Kind.QSL ? ApplicationMailGateway.ApplicationType.PHYSICAL_QSL
            : ApplicationMailGateway.ApplicationType.ONLINE_EYEBALL;
        ApplicationMailGateway.Correction correction = null;
        if (event.status() == ApplicationMailGateway.Status.CORRECTION_REQUIRED) {
            var round = application.getCorrections().stream().filter(value -> value.id().equals(event.correctionId()))
                .findFirst().orElseThrow();
            correction = new ApplicationMailGateway.Correction(link("application-correction", id, round.id(), round.token()),
                round.deadline(), round.instructions());
        }
        return new ApplicationMailGateway.Notice(id, spec.stationCallsign(), spec.call(), type, event.status(),
            event.occurredAt(), link("application-progress", id, application.getProgressToken()), correction);
    }

    private URI link(String page, String... fragments) {
        try {
            var raw = urls.getRaw();
            if (raw == null) { throw new IllegalArgumentException("No configured external URL"); }
            var base = raw.toURI();
            if (base.getHost() == null || base.getRawUserInfo() != null || base.getRawQuery() != null || base.getRawFragment() != null
                || !("https".equalsIgnoreCase(base.getScheme()) || "http".equalsIgnoreCase(base.getScheme()))) {
                throw new IllegalArgumentException("Invalid external URL");
            }
            String prefix = base.toASCIIString();
            if (!prefix.endsWith("/")) { prefix += "/"; }
            String fragment = java.util.Arrays.stream(fragments)
                .map(value -> URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20"))
                .collect(java.util.stream.Collectors.joining("/"));
            return URI.create(prefix + PAGE_ROOT + page + "#" + fragment);
        } catch (java.net.URISyntaxException error) { throw new IllegalArgumentException("Invalid external URL", error); }
    }

    private static ApplicationNotification find(CardApplication application, String id) {
        return application.getNotifications().stream().filter(value -> value.eventId().equals(id)).findFirst().orElse(null);
    }

    private static void replace(CardApplication application, ApplicationNotification updated) {
        application.setNotifications(application.getNotifications().stream()
            .map(value -> value.eventId().equals(updated.eventId()) ? updated : value).toList());
    }
}
