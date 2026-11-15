package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.application.CardApplication.Kind;
import com.bi1kbu.qsl.application.CardApplication.Selection;
import com.bi1kbu.qsl.application.CardApplication.State;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class CardApplicationTest {
    @Test
    void eyeballReservesTheWholeFullCallRegardlessOfSelectedDesigns() {
        var first = application("instance-a", Kind.EYEBALL, "BG1ABC/P",
            List.of(selection(null, "design-a"), selection(null, "design-b")));
        var anotherDesign = application("instance-a", Kind.EYEBALL, "BG1ABC/P",
            List.of(selection(null, "design-c")));

        assertThat(first.currentRequestKeys()).containsExactly(CardApplication.eyeballKey("instance-a", "BG1ABC/P"));
        assertThat(anotherDesign.currentRequestKeys()).isEqualTo(first.currentRequestKeys());
    }

    @Test
    void eyeballReservationSeparatesInstancesAndTheFullCallSuffix() {
        String reserved = CardApplication.eyeballKey("instance-a", "BG1ABC/P");

        assertThat(CardApplication.eyeballKey("instance-b", "BG1ABC/P")).isNotEqualTo(reserved);
        assertThat(CardApplication.eyeballKey("instance-a", "BG1ABC")).isNotEqualTo(reserved);
        assertThat(CardApplication.eyeballKey("instance-a", "BG1ABC/MM")).isNotEqualTo(reserved);
    }

    @Test
    void qslReservesEveryQsoIndependentlyOfItsSelectedDesign() {
        var first = application("instance-a", Kind.QSL, "BG1ABC",
            List.of(selection("qso-a", "design-a"), selection("qso-b", "design-a")));
        var otherDesigns = application("instance-a", Kind.QSL, "BG1ABC",
            List.of(selection("qso-a", "design-b"), selection("qso-b", "design-c")));

        assertThat(first.currentRequestKeys()).containsExactlyInAnyOrder(
            CardApplication.qsoKey("instance-a", "qso-a"), CardApplication.qsoKey("instance-a", "qso-b"));
        assertThat(otherDesigns.currentRequestKeys()).isEqualTo(first.currentRequestKeys());
    }

    @Test
    void qslReservationSeparatesInstancesAndQsoIds() {
        String reserved = CardApplication.qsoKey("instance-a", "qso-a");

        assertThat(CardApplication.qsoKey("instance-b", "qso-a")).isNotEqualTo(reserved);
        assertThat(CardApplication.qsoKey("instance-a", "qso-b")).isNotEqualTo(reserved);
    }

    @Test
    void eyeballAndQslReservationNamespacesCannotCollide() {
        assertThat(CardApplication.eyeballKey("instance-a", "same-value"))
            .isNotEqualTo(CardApplication.qsoKey("instance-a", "same-value"));
    }

    @ParameterizedTest
    @MethodSource("holdingStates")
    void pendingAndApprovedRequestsRetainKeysWithOrWithoutPendingAudit(Kind kind, State state) {
        var application = application(kind);
        var originalKeys = application.currentRequestKeys();
        application.setState(state);

        assertThat(originalKeys).isNotEmpty();
        assertThat(application.currentRequestKeys()).isEqualTo(originalKeys);
        application.setPendingAudit(audit());
        assertThat(application.currentRequestKeys()).isEqualTo(originalKeys);
        application.setPendingAudit(null);
        assertThat(application.currentRequestKeys()).isEqualTo(originalKeys);
    }

    @ParameterizedTest
    @MethodSource("releasingStates")
    void rejectedAndCompletedRequestsReleaseKeysOnlyAfterTheirAuditCompletes(Kind kind, State state) {
        var application = application(kind);
        var originalKeys = application.currentRequestKeys();
        application.setPendingAudit(audit());
        application.setState(state);

        assertThat(application.currentRequestKeys()).isEqualTo(originalKeys);
        application.setPendingAudit(null);
        assertThat(application.currentRequestKeys()).isEmpty();
        assertThat(application.getSpec().selections()).hasSize(2);
    }

    private static Stream<Arguments> holdingStates() {
        return Stream.of(Arguments.of(Kind.EYEBALL, State.PENDING), Arguments.of(Kind.EYEBALL, State.APPROVED),
            Arguments.of(Kind.QSL, State.PENDING), Arguments.of(Kind.QSL, State.APPROVED));
    }

    private static Stream<Arguments> releasingStates() {
        return Stream.of(Arguments.of(Kind.EYEBALL, State.REJECTED), Arguments.of(Kind.EYEBALL, State.COMPLETED),
            Arguments.of(Kind.QSL, State.REJECTED), Arguments.of(Kind.QSL, State.COMPLETED));
    }

    private static CardApplication application(Kind kind) {
        return application("instance-a", kind, "BG1ABC/P", kind == Kind.EYEBALL
            ? List.of(selection(null, "design-a"), selection(null, "design-b"))
            : List.of(selection("qso-a", "design-a"), selection("qso-b", "design-b")));
    }

    private static CardApplication application(String callsignId, Kind kind, String call, List<Selection> selections) {
        var application = new CardApplication();
        application.setSpec(new CardApplication.Spec(callsignId, kind, "BI1ABC", call, Instant.EPOCH,
            selections, new CardApplication.Delivery(CardApplication.Route.BUREAU, null, "bureau-a", null),
            null, null, "submission-digest"));
        return application;
    }

    private static Selection selection(String qsoId, String designId) {
        return new Selection(qsoId, qsoId == null ? null : "qso-revision", null, designId, "卡款", "design-version");
    }

    private static AuditEvent audit() {
        return new AuditEvent("decision-audit", Instant.EPOCH, "operator", "instance-a", "CardApplication",
            "application-a", "DECIDE", List.of());
    }
}
