package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.PostalAddress;
import com.bi1kbu.qsl.application.CardApplication.Contact;
import com.bi1kbu.qsl.application.CardApplication.Delivery;
import com.bi1kbu.qsl.application.CardApplication.Kind;
import com.bi1kbu.qsl.application.CardApplication.Route;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.reference.ReferenceText;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/** Validated internal command; public lookup keys must be resolved by the HTTP boundary. */
public record ApplicationSubmission(String requestId, String progressToken, Kind kind, String call,
                                    List<Selection> selections, Delivery delivery, String email,
                                    String message, @JsonInclude(JsonInclude.Include.NON_NULL) String callSubject) {
    public ApplicationSubmission(String requestId, String progressToken, Kind kind, String call,
                                 List<Selection> selections, Delivery delivery, String email, String message) {
        this(requestId, progressToken, kind, call, selections, delivery, email, message, null);
    }

    public record Selection(String qsoId, String designId) { }

    static String requiredSubject(String call) {
        String subject = CallsignSubject.suggestion(InputText.required(call, "对方呼号", 64));
        if (subject == null) { throw InputText.invalid("请输入对方呼号，例如 BG4TEST"); }
        return subject;
    }

    String requiredEyeballSubject() {
        if (callSubject != null) { return callSubject; }
        String suggested = CallsignSubject.suggestion(call);
        if (suggested == null) { throw InputText.invalid("此完整呼号无法自动识别，请填写呼号主体"); }
        return suggested;
    }

    public static ApplicationSubmission validate(ApplicationSubmission input, int maxEyeballDesigns) {
        if (input == null || input.kind() == null) { throw InputText.invalid("须明确申请类型"); }
        String token = input.progressToken();
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")
            || !Base64.getUrlEncoder().withoutPadding().encodeToString(Base64.getUrlDecoder().decode(token))
                .equals(token)) {
            throw InputText.invalid("申请查询凭据无效，请重新打开申请表单");
        }
        String label = input.kind() == Kind.EYEBALL ? "本次换卡使用的呼号" : "对方呼号";
        String call = InputText.required(input.call(), label, 64).toUpperCase(Locale.ROOT);
        String subject = CardApplication.normalizeConfirmedCallSubject(input.kind(), call, input.callSubject());
        int limit = input.kind() == Kind.EYEBALL ? maxEyeballDesigns : 20;
        if (input.selections() == null || input.selections().isEmpty() || input.selections().size() > limit) {
            throw InputText.invalid(input.kind() == Kind.EYEBALL
                ? "每次眼球申请须选择1至" + limit + "种卡款，每款一张" : "每次QSL申请须选择1至20条通联");
        }
        var unique = new HashSet<String>();
        var selections = input.selections().stream().map(value -> {
            if (value == null) { throw InputText.invalid("申请选项不能为空"); }
            String design = InputText.required(value.designId(), "卡款编号", 128);
            String qso = input.kind() == Kind.QSL ? InputText.required(value.qsoId(), "通联编号", 128) : null;
            if (input.kind() == Kind.EYEBALL && value.qsoId() != null) {
                throw InputText.invalid("眼球申请不能附带通联记录");
            }
            if (!unique.add(input.kind() == Kind.EYEBALL ? design : qso)) {
                throw InputText.invalid(input.kind() == Kind.EYEBALL ? "同一卡款每次只能选择一张" : "同一通联不能重复选择");
            }
            return new Selection(qso, design);
        }).toList();
        String email = ReferenceText.email(input.email());
        if (email == null) { throw InputText.invalid("通知邮箱不能为空"); }
        return new ApplicationSubmission(input.requestId(), token, input.kind(), call, selections,
            delivery(input.delivery()), email,
            InputText.optional(input.message(), "申请留言", 2000), subject);
    }

    static Delivery delivery(Delivery input) {
        if (input == null || input.route() == null) { throw InputText.invalid("请选择寄送方式"); }
        if (input.route() == Route.DIRECT) {
            if (input.bureauId() != null || input.proposedBureau() != null || input.contact() == null) {
                throw InputText.invalid("直邮须填写收件资料，不能同时选择卡片局");
            }
            var c = input.contact();
            var address = PostalAddress.required(c.addressLine1(), c.addressLine2());
            return new Delivery(Route.DIRECT, new Contact(InputText.required(c.recipient(), "收件人", 200),
                address.addressLine1(), address.addressLine2(), PostalAddress.country(c.country()),
                InputText.optional(c.postalCode(), "邮编", 32), InputText.optional(c.phone(), "电话", 64)), null, null);
        }
        if (input.contact() != null) { throw InputText.invalid("卡片局路线不能同时填写直邮收件资料"); }
        if (input.route() == Route.BUREAU) {
            if (input.proposedBureau() != null) { throw InputText.invalid("已选正式卡片局，不能同时提报新局"); }
            return new Delivery(Route.BUREAU, null, InputText.required(input.bureauId(), "卡片局编号", 128), null);
        }
        if (input.bureauId() != null) { throw InputText.invalid("提报新局不能同时选择正式卡片局"); }
        return new Delivery(Route.PROPOSED_BUREAU, null, null, BureauProposalModels.Details.validate(input.proposedBureau()));
    }
}
