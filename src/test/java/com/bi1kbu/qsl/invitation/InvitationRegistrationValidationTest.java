package com.bi1kbu.qsl.invitation;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.web.server.ResponseStatusException;

class InvitationRegistrationValidationTest {
    private final InvitationRegistrationValidation validation = new InvitationRegistrationValidation(new DefaultListableBeanFactory());
    @AfterEach void close() { validation.destroy(); }
    @Test void nativeValidPasswordAndEqualConfirmationPass() {
        assertThatCode(() -> validation.validate(input("ValidPassword123!", "ValidPassword123!"))).doesNotThrowAnyException();
    }
    @Test void nativePasswordCharacterRulesRejectHyphenWithoutEchoingTheSecret() {
        assertThatThrownBy(() -> validation.validate(input("invalid-password", "invalid-password")))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("密码").hasMessageNotContaining("invalid-password");
    }
    @Test void nativePrivateClassValidatorEnforcesPasswordConfirmation() {
        assertThatThrownBy(() -> validation.validate(input("ValidPassword123!", "DifferentPassword123!")))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("确认密码");
    }
    private static InvitationSignUpData input(String password, String confirmation) {
        var input = new InvitationSignUpData(); input.setUsername("invitee"); input.setDisplayName("Invited user");
        input.setEmail("invitee@example.invalid"); input.setPassword(password); input.setConfirmPassword(confirmation);
        return input;
    }
}
