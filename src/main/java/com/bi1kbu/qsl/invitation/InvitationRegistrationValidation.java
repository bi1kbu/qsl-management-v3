package com.bi1kbu.qsl.invitation;

import com.bi1kbu.qsl.api.InputText;
import jakarta.validation.Validator;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.validation.beanvalidation.SpringConstraintValidatorFactory;

/** Validates the actual Halo SignUpData constraints, including its class-level password match. */
@Component
public class InvitationRegistrationValidation implements DisposableBean {
    private static final Map<String, String> LABELS = Map.of("username", "用户名", "displayName", "显示名称",
        "email", "邮箱", "password", "密码", "confirmPassword", "确认密码", "agreedToTerms", "注册协议");
    private final LocalValidatorFactoryBean factory;
    private final Validator validator;
    @Autowired
    public InvitationRegistrationValidation(ApplicationContext context) {
        this(context.getAutowireCapableBeanFactory());
    }
    InvitationRegistrationValidation(AutowireCapableBeanFactory beans) {
        factory = new LocalValidatorFactoryBean();
        // Halo's class-level validator is private; use Spring's instantiation as its native controller does.
        factory.setConstraintValidatorFactory(new SpringConstraintValidatorFactory(beans));
        factory.afterPropertiesSet();
        validator = factory.getValidator();
    }
    public void validate(InvitationSignUpData input) {
        if (input == null) { throw InputText.invalid("须提供原生注册资料"); }
        var violations = validator.validate(input);
        if (!violations.isEmpty()) {
            String fields = violations.stream().map(value -> LABELS.getOrDefault(value.getPropertyPath().toString(), "注册资料"))
                .distinct().sorted().collect(Collectors.joining("、"));
            throw InputText.invalid(fields + "未通过 Halo 注册校验，请按表单提示核对；两次密码须一致");
        }
    }
    @Override public void destroy() { factory.close(); }
}
