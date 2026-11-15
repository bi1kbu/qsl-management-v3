package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.application.CardApplication.State;
import com.bi1kbu.qsl.migration.V2ApplicationInspection.Application;
import com.bi1kbu.qsl.migration.V2ApplicationInspection.Association;
import com.bi1kbu.qsl.migration.V2ApplicationInspection.Issue;
import com.bi1kbu.qsl.migration.V2ApplicationInspection.LinkState;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** Applies confirmed historical dispositions without writing applications, cards or reservations. */
public final class V2ApplicationDisposition {
    private V2ApplicationDisposition() { }

    public static Plan plan(V2ApplicationInspection.Report inspection) {
        var entries = new ArrayList<Entry>();
        for (var application : inspection.applications()) {
            entries.add(planApplication(application, inspection.issues()));
        }
        Set<V2SourceReader.SourceName> applicationSources = entries.stream()
            .map(Entry::source).collect(Collectors.toSet());
        var sourceIssues = inspection.issues().stream()
            .filter(issue -> !applicationSources.contains(issue.source())).toList();
        return new Plan(List.copyOf(entries), sourceIssues);
    }

    private static Entry planApplication(Application application, List<Issue> inspectionIssues) {
        var reviewed = reviewState(application);
        boolean eyeball = application.source().kind().equals("ExchangeRequest");
        var problems = new ArrayList<Problem>();
        inspectionIssues.stream().filter(issue -> issue.source().equals(application.source()))
            .filter(issue -> !resolvedByConfirmedDisposition(application, reviewed, issue))
            .forEach(issue -> problems.add(new Problem(issue.code().name(), issue.path(), issue.cardRecordName())));
        if (reviewed == null && problems.isEmpty()) {
            problems.add(new Problem("UNKNOWN_REVIEW_STATUS", "/status/reviewStatus", null));
        }
        var bindings = new ArrayList<CardBinding>();
        var uncreated = new ArrayList<UncreatedItem>();
        // Rejected history has no work to reserve; missing creation evidence must remain unknown.
        // Positive creation claims or references still retain the inspection's review conflicts.
        if (eyeball && reviewed != State.REJECTED && application.cardCreated() == null
            && application.associations().stream().allMatch(link -> blank(link.declaredCardName()))) {
            problems.add(new Problem("CREATION_DECLARATION_MISSING", "/status/cardCreated", null));
        }

        State target = reviewed;
        if (reviewed == State.APPROVED) {
            if (eyeball) {
                target = planApprovedEyeball(application, bindings, uncreated);
            } else {
                for (var link : application.associations()) {
                    if (link.state() == LinkState.EXPLICIT_MATCH && "成功".equals(link.itemCreationStatus())) {
                        bind(link, bindings);
                    } else if (isUncreatedQslItem(link)) {
                        if (link.candidateCardNames().isEmpty()) {
                            addUncreated(link, uncreated);
                        } else {
                            problems.add(new Problem("UNCREATED_QSO_HAS_CARD_CANDIDATE",
                                "/status/createdCards", null));
                        }
                    }
                }
                boolean allCreated = !application.associations().isEmpty()
                    && application.associations().stream().allMatch(link ->
                        link.state() == LinkState.EXPLICIT_MATCH && "成功".equals(link.itemCreationStatus()));
                target = allCreated ? State.COMPLETED : uncreated.isEmpty() ? null : State.APPROVED;
            }
        } else if (reviewed == State.PENDING) {
            for (var link : application.associations()) {
                if (eyeball ? isUncreatedEyeball(application, link) : isUncreatedQslItem(link)) {
                    if (!eyeball && !link.candidateCardNames().isEmpty()) {
                        problems.add(new Problem("UNCREATED_QSO_HAS_CARD_CANDIDATE",
                            "/status/createdCards", null));
                    } else {
                        addUncreated(link, uncreated);
                    }
                }
            }
        }
        if (target == null && problems.isEmpty()) {
            problems.add(new Problem("CREATION_EVIDENCE_UNRESOLVED", "/status", null));
        }
        if (!problems.isEmpty()) {
            target = null;
        }
        return new Entry(application.source(), reviewed, target, List.copyOf(bindings),
            List.copyOf(uncreated), List.copyOf(problems));
    }

    private static State planApprovedEyeball(Application application, List<CardBinding> bindings,
        List<UncreatedItem> uncreated) {
        if (application.associations().size() != 1) {
            return null;
        }
        var link = application.associations().getFirst();
        if (link.state() == LinkState.HISTORY_CREATED_PLACEHOLDER) {
            // The confirmed historical declaration closes the application without inventing a link.
            return State.COMPLETED;
        }
        if (link.state() == LinkState.EXPLICIT_MATCH) {
            bind(link, bindings);
            return State.COMPLETED;
        }
        if (isUncreatedEyeball(application, link)) {
            addUncreated(link, uncreated);
            return State.APPROVED;
        }
        return null;
    }

    private static boolean resolvedByConfirmedDisposition(Application application, State reviewed, Issue issue) {
        if (reviewed != State.APPROVED) {
            return false;
        }
        if (application.source().kind().equals("ExchangeRequest")) {
            return switch (issue.code()) {
                case HISTORY_LINK_REQUIRES_REVIEW -> application.associations().size() == 1
                    && application.associations().getFirst().state() == LinkState.HISTORY_CREATED_PLACEHOLDER;
                case APPROVED_LINK_UNRESOLVED -> application.associations().size() == 1
                    && isUncreatedEyeball(application, application.associations().getFirst());
                default -> false;
            };
        }
        // Failed and not-yet-attempted QSL items continue through 3.0. Their independent
        // unknown-state, conflicting-card or malformed-selection issues are retained.
        return issue.code() == V2ApplicationInspection.Code.APPROVED_LINK_UNRESOLVED
            || issue.code() == V2ApplicationInspection.Code.QSL_RESULT_UNRESOLVED;
    }

    private static boolean isUncreatedEyeball(Application application, Association link) {
        return Boolean.FALSE.equals(application.cardCreated()) && link.state() == LinkState.NO_EXPLICIT_LINK
            && blank(link.declaredCardName());
    }

    private static boolean isUncreatedQslItem(Association link) {
        return link.state() == LinkState.NO_EXPLICIT_LINK && blank(link.declaredCardName())
            && (link.itemCreationStatus() == null || "失败".equals(link.itemCreationStatus()));
    }

    private static void bind(Association link, List<CardBinding> bindings) {
        for (var version : V2ApplicationInspection.versions(link.cardVersions())) {
            bindings.add(new CardBinding(link.declaredCardName(), link.qsoRecordName(), version));
        }
    }

    private static void addUncreated(Association link, List<UncreatedItem> items) {
        for (var version : V2ApplicationInspection.versions(link.cardVersions())) {
            items.add(new UncreatedItem(link.qsoRecordName(), version));
        }
    }

    private static State reviewState(Application application) {
        var review = application.review().status();
        if (application.source().kind().equals("ExchangeRequest")) {
            if ("已通过".equals(review)) { return State.APPROVED; }
            if ("已拒绝".equals(review)) { return State.REJECTED; }
            if ("待审核".equals(review)) { return State.PENDING; }
        } else if (application.source().kind().equals("QslCardRequest")) {
            if ("通过".equals(review)) { return State.APPROVED; }
            if ("拒绝".equals(review)) { return State.REJECTED; }
            if ("待处理".equals(review)) { return State.PENDING; }
        }
        return null;
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }

    public record Plan(List<Entry> entries, List<Issue> sourceIssues) { }

    /** A null targetState excludes this entry from conversion until its problems are resolved. */
    public record Entry(V2SourceReader.SourceName source, State reviewState, State targetState,
                        List<CardBinding> cardBindings, List<UncreatedItem> uncreatedItems,
                        List<Problem> problems) { }
    /** One old physical card/version link; existing cards are never regrouped by current capacity. */
    public record CardBinding(String sourceCardName, String sourceQsoName, String cardVersion) { }
    public record UncreatedItem(String sourceQsoName, String cardVersion) { }
    /** Codes include the inspection's enum names plus disposition-specific missing-evidence codes. */
    public record Problem(String code, String path, String sourceCardName) { }
}
