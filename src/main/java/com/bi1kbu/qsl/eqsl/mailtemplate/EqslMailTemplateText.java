package com.bi1kbu.qsl.eqsl.mailtemplate;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.eqsl.template.EqslTemplateText;
import java.util.LinkedHashSet;

/** The same literal QSO placeholders as the image, with email-specific header limits. */
public final class EqslMailTemplateText {
    public static final int MAX_SUBJECT = 200;
    private EqslMailTemplateText() { }

    public static void validate(String subject, String body) {
        subject(subject);
        EqslTemplateText.validate(subject);
        validateBody(body == null ? "" : body);
    }

    static void validateDraft(String subject, String body) {
        if (subject.isEmpty()) { validateBody(body); }
        else { validate(subject, body); }
    }

    private static void validateBody(String text) {
        EqslTemplateText.validate(text);
        body(text);
    }

    public static EqslMailTemplateModels.Rendered render(String subject, String body, ApiModels.QsoView qso) {
        validate(subject, body);
        String sourceBody = body == null ? "" : body;
        var values = EqslTemplateText.values(qso);
        String renderedSubject = EqslTemplateText.replace(subject, values);
        String renderedBody = EqslTemplateText.replace(sourceBody, values);
        subject(renderedSubject);
        body(renderedBody);
        var missing = new LinkedHashSet<>(EqslTemplateText.missingFields(subject, values));
        missing.addAll(EqslTemplateText.missingFields(sourceBody, values));
        return new EqslMailTemplateModels.Rendered(renderedSubject, renderedBody, java.util.List.copyOf(missing));
    }

    private static void subject(String value) {
        if (value == null || value.isBlank() || value.length() > MAX_SUBJECT
            || value.codePoints().anyMatch(point -> Character.isISOControl(point) || point == 0x2028 || point == 0x2029)) {
            throw InputText.invalid("邮件标题须为非空单行文字，最多 200 个字符，不能含控制字符");
        }
    }

    private static void body(String value) {
        if (value.codePoints().anyMatch(point -> Character.isISOControl(point) && point != '\n' && point != '\r' && point != '\t')) {
            throw InputText.invalid("邮件正文不能包含换行、制表以外的控制字符");
        }
    }
}
