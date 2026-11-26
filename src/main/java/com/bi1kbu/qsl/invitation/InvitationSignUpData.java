package com.bi1kbu.qsl.invitation;

import run.halo.app.core.user.service.SignUpData;

/** Halo 2.27 adds this native field; the plugin compiles against the 2.23 API. */
public class InvitationSignUpData extends SignUpData {
    private Boolean agreedToTerms;
    public Boolean getAgreedToTerms() { return agreedToTerms; }
    public void setAgreedToTerms(Boolean value) { agreedToTerms = value; }
}
