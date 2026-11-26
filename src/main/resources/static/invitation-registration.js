(() => {
  "use strict";
  const base = "/apis/api.qsl.halo.run/v1alpha1/registration-invitation";
  const element = (id) => document.getElementById(id);
  const form = element("registration-form");
  const fields = element("registration-fields");
  const invitationCode = element("invitation-code");
  const callsign = element("callsign");
  const verifyButton = element("verify-invitation");
  const sendButton = element("send-code");
  const fragment = location.hash.slice(1).split(".");
  const shortCode = /^(?=.*[A-HJ-NP-Z])(?=.*[0-9])[A-HJ-NP-Z0-9]{8}$/i;
  const legacyCode = /^[A-Za-z0-9_-]{43}$/;
  let allowRegistration = form.dataset.allowRegistration === "true";
  let token = "";
  let requestId;
  let csrf;
  let nativeCsrf;
  let busy = false;
  let lastState;
  let sendTimer;
  let loginTimer;
  let resendAt = 0;

  function validCode(value) {
    if (shortCode.test(value)) return value.toUpperCase();
    return legacyCode.test(value) ? value : "";
  }
  function uppercaseCallsign() {
    const uppercase = callsign.value.replace(/[a-z]/g, (letter) => letter.toUpperCase());
    if (uppercase === callsign.value) return;
    const { selectionStart, selectionEnd, selectionDirection } = callsign;
    callsign.value = uppercase;
    callsign.setSelectionRange(selectionStart, selectionEnd, selectionDirection);
  }
  function message(value, error = false) {
    element("status").textContent = value;
    element("status").dataset.error = String(error);
  }
  function rememberRequest(value) {
    requestId = value;
    // Only the bearer invitation and non-secret command ID stay in the fragment; no form data is stored.
    history.replaceState(null, "", location.pathname + (token ? "#" + token + (value ? "." + value : "") : ""));
    element("request-id").textContent = value || "";
    element("request-label").hidden = !value;
    element("registration-links").hidden = Boolean(value);
  }
  function lockInvitation(locked) {
    invitationCode.readOnly = locked;
    verifyButton.disabled = locked;
  }
  function hideRegistrationFields() {
    fields.hidden = true;
    fields.disabled = true;
    nativeCsrf = null;
    element("expiry").hidden = true;
  }
  function showRegistrationClosed() {
    allowRegistration = false;
    form.hidden = true;
    element("normal-registration").hidden = true;
    hideRegistrationFields();
    message("暂不允许注册新用户");
  }
  async function responseMessage(response) {
    const body = await response.text();
    const fallback = "暂时无法完成此操作，请稍后重试。";
    if (!body) return fallback;
    try {
      const value = JSON.parse(body);
      const error = Array.isArray(value.errors) ? value.errors[0] : null;
      return (typeof error === "string" ? error : error?.message)
        || value.message || value.detail || fallback;
    } catch { return fallback; }
  }
  async function post(path, body) {
    const response = await fetch(base + path, {
      method: "POST", credentials: "same-origin", cache: "no-store",
      headers: { "Content-Type": "application/json", "X-QSL-Self-CSRF": csrf },
      body: JSON.stringify(body),
    });
    if (!response.ok) {
      const error = new Error(await responseMessage(response)); error.status = response.status; throw error;
    }
    return response.json();
  }
  async function session() {
    const response = await fetch(base + "/session", { credentials: "same-origin", cache: "no-store" });
    if (!response.ok) throw new Error(await responseMessage(response));
    const value = await response.json();
    if (!value.token) throw new Error("页面已过期，请刷新后重试。");
    csrf = value.token;
  }
  function agreementLink(agreement) {
    const span = document.createElement("span");
    span.textContent = "《" + agreement.title + "》";
    if (!agreement.url) return span;
    const url = new URL(agreement.url, location.origin);
    if (url.protocol !== "https:" && url.protocol !== "http:") return span;
    const anchor = document.createElement("a");
    anchor.href = url.href; anchor.target = "_blank"; anchor.rel = "noopener noreferrer";
    anchor.textContent = span.textContent; return anchor;
  }
  async function context() {
    const value = await post("/context", { token });
    const options = value.registration;
    if (!options.allowRegistration) {
      showRegistrationClosed(); return;
    }
    nativeCsrf = value.nativeCsrf;
    for (const [id, min, max] of [["username", options.limits.usernameMin, options.limits.usernameMax],
      ["password", options.limits.passwordMin, options.limits.passwordMax],
      ["confirmPassword", options.limits.passwordMin, options.limits.passwordMax]]) {
      element(id).minLength = min; element(id).maxLength = max;
    }
    element("username-hint").textContent = "用户名长度 " + options.limits.usernameMin + "–" + options.limits.usernameMax + " 个字符，须符合站点注册规则。";
    element("password-hint").textContent = "密码长度 " + options.limits.passwordMin + "–" + options.limits.passwordMax + " 个字符，两次输入须一致。";
    element("email-verification").hidden = !options.mustVerifyEmailOnRegistration;
    element("emailCode").required = options.mustVerifyEmailOnRegistration;
    element("agreement-section").hidden = options.agreements.length === 0;
    element("agreedToTerms").required = options.agreements.length > 0;
    element("agreements").replaceChildren(...options.agreements.map(agreementLink));
    const startsAt = new Date(value.createdAt);
    const endsAt = new Date(value.expiresAt);
    const days = (endsAt.getTime() - startsAt.getTime()) / 86_400_000;
    element("expiry").textContent = days > 0
      ? "邀请链接有效期（本地时间）：" + startsAt.toLocaleString() + " 至 " + endsAt.toLocaleString()
        + (Number.isInteger(days) ? "（" + days + " 天）" : "")
      : "邀请链接有效期至 " + endsAt.toLocaleString() + "（本地时间）";
    element("expiry").hidden = !Number.isFinite(endsAt.getTime());
    fields.hidden = false; fields.disabled = false;
    element("check-result").hidden = true;
    if (lastState !== "FAILED") message("请填写注册资料。");
  }
  async function verifyInvitation() {
    if (!allowRegistration || busy || requestId && lastState !== "FAILED") return;
    const entered = validCode(invitationCode.value.trim());
    if (!entered) {
      hideRegistrationFields();
      message("请输入 8 位邀请码，须包含字母和数字，不含 O 和 I。", true);
      return;
    }
    invitationCode.value = entered;
    token = entered;
    hideRegistrationFields();
    busy = true;
    lockInvitation(true);
    message("正在核对邀请码…");
    try {
      await session();
      await context();
      if (!fields.hidden) rememberRequest(requestId);
    } catch (error) {
      message(error.message, true);
    } finally {
      busy = false;
      lockInvitation(false);
    }
  }
  function showLoginCountdown() {
    const login = element("success-login");
    const countdown = element("login-countdown");
    const deadline = Date.now() + 10000;
    element("registration-success").hidden = false;
    login.focus();
    function update() {
      const remaining = deadline - Date.now();
      if (remaining <= 0) {
        countdown.textContent = "正在打开登录页…";
        location.replace(login.href);
        return;
      }
      countdown.textContent = Math.ceil(remaining / 1000) + " 秒后自动跳转到登录页。";
      loginTimer = setTimeout(update, Math.min(1000, remaining));
    }
    update();
  }
  async function showResult(value) {
    lastState = value.state;
    rememberRequest(value.requestId);
    if (value.state === "COMPLETED") {
      form.hidden = true; element("check-result").hidden = true;
      message(value.currentAccountMatches ? (value.claimedCallsign
        ? "注册已完成，已认领 " + value.claimedCallsign + "。登录后可在「我的呼号」查看。"
        : "注册已完成，可以登录。")
        : "此邀请注册的历史记录已完成，但当前账号身份未能匹配；请联系管理员核对。");
      if (value.currentAccountMatches) showLoginCountdown();
    } else if (value.state === "FAILED") {
      message(value.reason || "注册未完成，请更正后重新提交。", true);
      element("registration-links").hidden = false;
      lockInvitation(false);
      try {
        await context();
        element("submit").textContent = "更正后重新提交";
      } catch (error) {
        hideRegistrationFields();
        message((value.reason || "注册未完成") + "\n" + error.message, true);
      }
    } else if (value.state === "ARCHIVED") {
      fields.disabled = true;
      element("check-result").hidden = true;
      message(value.reason || "原请求已归档，请联系管理员核对。", true);
    } else {
      fields.disabled = true; element("check-result").hidden = false;
      message(value.reason || "注册结果待核对，请保留原请求编号；不会自动重新注册。", true);
    }
  }
  async function check() {
    if (!requestId || busy) return;
    busy = true; element("check-result").disabled = true;
    try { await session(); await showResult(await post("/status", { requestId, token })); }
    catch (error) { message(error.message + "\n请保留原请求编号，不要重新注册。", true); element("check-result").hidden = false; }
    finally { busy = false; element("check-result").disabled = false; }
  }
  form.addEventListener("submit", async (event) => {
    event.preventDefault();
    if (!allowRegistration || busy || (requestId && lastState !== "FAILED")) return;
    if (fields.hidden) { await verifyInvitation(); return; }
    element("username").value = element("username").value.trim();
    uppercaseCallsign();
    callsign.value = callsign.value.trim();
    callsign.setCustomValidity(/^(?=.*[A-Z])(?=.*[0-9])[A-Z0-9]+$/.test(callsign.value)
      ? "" : "请填写包含英文字母和数字的主体呼号。");
    element("confirmPassword").setCustomValidity(element("password").value === element("confirmPassword").value ? "" : "两次密码不一致");
    if (!form.reportValidity()) return;
    const registration = Object.fromEntries(["username", "email", "emailCode", "password", "confirmPassword"]
      .map((key) => [key, element(key).value]));
    registration.displayName = callsign.value;
    registration.agreedToTerms = element("agreedToTerms").checked;
    busy = true; fields.disabled = true;
    lockInvitation(true);
    rememberRequest(crypto.randomUUID()); lastState = "UNKNOWN";
    message("正在提交注册请求，请勿重复提交…");
    try { await showResult(await post("/signup", { requestId, token, callsign: callsign.value, registration })); }
    catch (error) {
      if ([400, 401, 403, 404, 409, 415, 429].includes(error.status)) {
        rememberRequest(null); lastState = null; fields.disabled = false; lockInvitation(false);
        message(error.message, true);
      } else {
        element("check-result").hidden = false;
        message(error.message + "\n注册结果待核对，请保留原请求编号，不要重新注册。", true);
      }
    } finally {
      element("password").value = ""; element("confirmPassword").value = ""; element("emailCode").value = "";
      busy = false;
    }
  });
  invitationCode.addEventListener("input", () => {
    if (!allowRegistration || busy || requestId && lastState !== "FAILED") return;
    hideRegistrationFields();
    token = "";
    rememberRequest(null);
    lastState = null;
    message("");
  });
  verifyButton.addEventListener("click", verifyInvitation);
  callsign.addEventListener("input", (event) => {
    callsign.setCustomValidity("");
    if (!event.isComposing) uppercaseCallsign();
  });
  callsign.addEventListener("compositionend", uppercaseCallsign);
  element("confirmPassword").addEventListener("input", () => element("confirmPassword").setCustomValidity(""));
  element("password").addEventListener("input", () => element("confirmPassword").setCustomValidity(""));
  function emailMessage(value, error = false) {
    const status = element("code-status");
    status.textContent = value;
    status.dataset.error = String(error);
  }
  function updateResendButton() {
    const seconds = Math.ceil((resendAt - Date.now()) / 1000);
    sendButton.disabled = seconds > 0;
    sendButton.textContent = seconds > 0 ? seconds + " 秒后重新获取" : "获取验证码";
    if (seconds > 0) sendTimer = setTimeout(updateResendButton, 1000);
  }
  element("email").addEventListener("input", () => {
    element("emailCode").value = "";
    emailMessage("");
  });
  sendButton.addEventListener("click", async () => {
    if (busy || fields.hidden || sendButton.disabled || element("email-verification").hidden
      || !element("email").reportValidity() || !nativeCsrf?.headerName || !nativeCsrf?.token) return;
    const email = element("email").value;
    sendButton.disabled = true;
    sendButton.textContent = "正在发送…";
    try {
      // Halo owns email validation and the IP rate limiter for this native endpoint.
      const response = await fetch("/signup/send-email-code", { method: "POST", credentials: "same-origin", cache: "no-store",
        headers: { "Content-Type": "application/json", [nativeCsrf.headerName]: nativeCsrf.token },
        body: JSON.stringify({ email }) });
      if (!response.ok) throw new Error(await responseMessage(response));
      if (element("email").value === email) emailMessage("验证码请求已提交，请检查邮箱。");
      resendAt = Date.now() + 60000;
    } catch (error) { emailMessage(error.message, true); }
    finally { updateResendButton(); }
  });
  element("check-result").addEventListener("click", check);
  addEventListener("pagehide", () => {
    clearTimeout(sendTimer);
    clearTimeout(loginTimer);
  });
  async function initialize() {
    if (allowRegistration) {
      form.hidden = false;
      element("normal-registration").hidden = false;
    } else {
      showRegistrationClosed();
    }
    const [submittedCode, originalRequest] = fragment;
    if (!submittedCode) return;
    const initialCode = validCode(submittedCode);
    if (!initialCode || fragment.length > 2 || (originalRequest && !/^[0-9a-f-]{36}$/.test(originalRequest))) {
      if (allowRegistration) message("邀请链接格式无效，可以在下方填写完整邀请码。", true);
      return;
    }
    invitationCode.value = initialCode;
    if (originalRequest) {
      token = initialCode;
      lastState = "UNKNOWN";
      rememberRequest(originalRequest);
      lockInvitation(true);
      await check();
    } else if (allowRegistration) {
      await verifyInvitation();
    }
  }
  initialize();
})();
