package com.bi1kbu.qsl.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class PostalAddressTest {
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t", "　"})
    void aPostalBoxNeedsNoRegionAndAnOptionalAddressMayBeEmpty(String absent) {
        assertThat(PostalAddress.required(absent, " PO Box  42 "))
            .isEqualTo(new PostalAddress(null, "PO Box  42"));
        assertThat(PostalAddress.optional(absent, absent).text()).isNull();
        assertThat(PostalAddress.optional("北京", absent).addressLine2()).isNull();
        invalid(() -> PostalAddress.required("北京", absent));
        invalid(() -> PostalAddress.requiredCountry(absent));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\r", "\n", "\r\n", "\u2028", "\u2029", "\u0085"})
    void rejectsExtraLinesInsteadOfReflowingOrTruncating(String delimiter) {
        String multiline = "A" + delimiter + "B";
        invalid(() -> PostalAddress.optional(multiline, "Road"));
        invalid(() -> PostalAddress.required(null, multiline));
        invalid(() -> PostalAddress.country(multiline));
    }

    @Test
    void theAddressLimitIsSharedAndSeparateFromCountry() {
        String street = "号".repeat(1998);
        var address = PostalAddress.required(" 北京 ", street);
        assertThat(address.text()).isEqualTo("北京\n" + street);
        invalid(() -> PostalAddress.required("北京市", street));
        invalid(() -> PostalAddress.optional("市".repeat(2001), null));
        assertThat(PostalAddress.requiredCountry(" 国 ")).isEqualTo("国");
        assertThat(PostalAddress.country("国".repeat(200))).hasSize(200);
        invalid(() -> PostalAddress.country("国".repeat(201)));
    }

    private static void invalid(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(400));
    }
}
