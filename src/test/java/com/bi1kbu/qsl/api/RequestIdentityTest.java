package com.bi1kbu.qsl.api;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RequestIdentityTest {
    @Test
    void commandDigestDistinguishesBoundariesNullAndOriginalUnicode() {
        assertThat(RequestIdentity.digest("a", "bc")).isNotEqualTo(RequestIdentity.digest("ab", "c"));
        assertThat(RequestIdentity.digest((String) null)).isNotEqualTo(RequestIdentity.digest(""));
        assertThat(RequestIdentity.digest("北京·测试", "14.074"))
            .isEqualTo(RequestIdentity.digest("北京·测试", "14.074"))
            .isNotEqualTo(RequestIdentity.digest("北京测试", "14.074"));
    }
}
