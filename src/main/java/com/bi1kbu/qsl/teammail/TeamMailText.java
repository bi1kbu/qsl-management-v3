package com.bi1kbu.qsl.teammail;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Plain text placeholders are replaced once; filled values cannot introduce more substitutions. */
public final class TeamMailText {
    public static final int MAX_SUBJECT = 200;
    public static final int MAX_BODY = 20_000;
    private static final Pattern VARIABLE = Pattern.compile("\\{\\{\\s*([\\p{L}\\p{N}_]{1,64})\\s*}}");
    private TeamMailText() { }

    public static List<String> variables(String subject, String body) {
        validateContent(subject, body);
        var fields = new LinkedHashSet<String>();
        for (String text : List.of(subject, body)) {
            var matcher = VARIABLE.matcher(text);
            while (matcher.find()) { fields.add(matcher.group(1)); }
            String remaining = matcher.replaceAll("");
            if (remaining.contains("{{") || remaining.contains("}}")) {
                throw InputText.invalid("模板变量须写为 {{变量名}}，名称仅含中文、字母、数字或下划线，最多 64 个字符");
            }
        }
        if (fields.size() > 30) { throw InputText.invalid("每份邮件模板最多包含 30 个不同变量"); }
        return List.copyOf(fields);
    }

    public static Rendered render(String subject, String body, Map<String, String> values) {
        var fields = variables(subject, body);
        Map<String, String> provided = values == null ? Map.of() : values;
        if (provided.size() > 30 || !fields.containsAll(provided.keySet())) {
            throw InputText.invalid("填空字段须与当前邮件模板一致，请重新核对");
        }
        for (String field : fields) {
            String value = provided.get(field);
            if (value == null || value.isBlank()) { throw InputText.invalid("请填写模板变量：" + field); }
            if (value.length() > MAX_BODY) { throw InputText.invalid("模板变量内容超过 20000 个字符"); }
            validUnicode(value);
        }
        String renderedSubject = replace(subject, provided);
        String renderedBody = replace(body, provided);
        validateContent(renderedSubject, renderedBody);
        return new Rendered(renderedSubject, renderedBody);
    }

    private static String replace(String source, Map<String, String> values) {
        var matcher = VARIABLE.matcher(source);
        var result = new StringBuilder();
        while (matcher.find()) { matcher.appendReplacement(result, Matcher.quoteReplacement(values.get(matcher.group(1)))); }
        matcher.appendTail(result);
        return result.toString();
    }

    public static void validateContent(String subject, String body) {
        if (subject == null || subject.isBlank() || subject.length() > MAX_SUBJECT
            || subject.codePoints().anyMatch(point -> Character.isISOControl(point) || point == 0x2028 || point == 0x2029)) {
            throw InputText.invalid("邮件标题须为非空单行文字，最多 200 个字符，不能含控制字符");
        }
        if (body == null || body.length() > MAX_BODY
            || body.codePoints().anyMatch(point -> Character.isISOControl(point) && point != '\n' && point != '\r' && point != '\t')) {
            throw InputText.invalid("邮件正文须为纯文本，最多 20000 个字符，不能包含换行、制表以外的控制字符");
        }
        validUnicode(subject); validUnicode(body);
    }

    public static String mailbox(String value) {
        String address = InputText.required(value, "收件邮箱", 254);
        if (address.codePoints().anyMatch(point -> Character.isISOControl(point) || point == 0x2028 || point == 0x2029)) {
            throw InputText.invalid("须填写一个有效的收件邮箱，不支持多个地址或显示名称");
        }
        validUnicode(address);
        try {
            var parsed = InternetAddress.parse(address, true);
            if (parsed.length != 1 || parsed[0].isGroup() || parsed[0].getPersonal() != null
                || !address.equals(parsed[0].getAddress())) { throw new AddressException(); }
            parsed[0].validate();
        } catch (AddressException error) {
            throw InputText.invalid("须填写一个有效的收件邮箱，不支持多个地址或显示名称");
        }
        return address;
    }

    private static void validUnicode(String text) {
        for (int index = 0; index < text.length(); index++) {
            char value = text.charAt(index);
            if (Character.isHighSurrogate(value)) {
                if (++index == text.length() || !Character.isLowSurrogate(text.charAt(index))) {
                    throw InputText.invalid("邮件内容包含无效 Unicode 字符");
                }
            } else if (Character.isLowSurrogate(value)) { throw InputText.invalid("邮件内容包含无效 Unicode 字符"); }
        }
    }

    public static String actorKey(Account account) {
        return RequestIdentity.digest(account.username(), account.createdAt().toString());
    }
    public static void senderName(String name) {
        if (name == null || name.isBlank() || name.length() > 500
            || name.codePoints().anyMatch(point -> Character.isISOControl(point) || point == 0x2028 || point == 0x2029)) {
            throw InputText.invalid("发件显示名称须为非空单行文字，最多 500 个字符");
        }
        validUnicode(name);
    }
    public static String previewDigest(Account account, String recipient, String subject, String body,
                                       String senderAddress, String senderName) {
        return RequestIdentity.digest("team-mail-preview-v1", actorKey(account), recipient, subject, body, senderAddress, senderName);
    }
    public static String requestDigest(String recipient, String subject, String body, String previewDigest) {
        return RequestIdentity.digest(recipient, subject, body, previewDigest);
    }
    public static String requestDigest(TeamMailMessage.Spec spec) {
        return requestDigest(spec.recipient(), spec.subject(), spec.body(), previewDigest(spec.creator(), spec.recipient(),
            spec.subject(), spec.body(), spec.senderAddress(), spec.senderName()));
    }
    public static String messageId(Account account, String requestId) {
        return RequestIdentity.name("team-mail", actorKey(account), requestId);
    }
    public record Rendered(String subject, String body) { }
}
