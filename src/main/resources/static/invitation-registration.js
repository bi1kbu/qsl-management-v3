(() => {
  "use strict";
  const base = "/apis/api.qsl.halo.run/v1alpha1/registration-invitation";
  const element = (id) => document.getElementById(id);
  const form = element("registration-form");
  const fields = element("registration-fields");
  const fragment = location.hash.slice(1).split(".");
  const token = fragment[0] || "";
  let requestId = fragment[1] || null;
  let csrf;
  let nativeCsrf;
  let busy = false;
  let lastState = requestId ? "UNKNOWN" : null;
  let sendTimer;

  function message(value, error = false) {
    element("status").textContent = value;
    element("status").dataset.error = String(error);
  }
  function rememberRequest(value) {
    requestId = value;
    // Only the bearer invitation and non-secret command ID stay in the fragment; no form data is stored.
    history.replaceState(null, "", location.pathname + "#" + token + (value ? "." + value : ""));
    element("request-id").textContent = value || "";
    element("request-label").hidden = !value;
  }
  async function responseMessage(response) {
    const body = await response.text();
    if (!body) return "请求未完成（" + response.status + "）";
    try {
      const value = JSON.parse(body);
      return value.message || value.detail || value.title || "请求未完成（" + response.status + "）";
    } catch { return "请求未完成（" + response.status + "）"; }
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
    if (!value.token) throw new Error("无法取得页面安全校验，请重新读取");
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
      message("站点当前未开放注册，请联系管理员。", true); form.hidden = true; return;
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
    form.hidden = false; fields.disabled = false;
    element("check-result").hidden = true;
    if (lastState !== "FAILED") message("请填写注册资料。");
  }
  async function showResult(value) {
    lastState = value.state;
    rememberRequest(value.requestId);
    if (value.state === "COMPLETED") {
      form.hidden = true; element("check-result").hidden = true;
      message(value.currentAccountMatches ? "注册已完成，可以登录后申请认领呼号。"
        : "此邀请注册的历史记录已完成，但当前账号身份未能匹配；请联系管理员核对。");
    } else if (value.state === "FAILED") {
      message(value.reason || "注册未完成，请更正后重新提交。", true);
      await context();
      element("submit").textContent = "更正后重新提交";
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
    if (busy || (requestId && lastState !== "FAILED")) return;
    element("username").value = element("username").value.trim();
    element("displayName").value = element("displayName").value.trim();
    element("confirmPassword").setCustomValidity(element("password").value === element("confirmPassword").value ? "" : "两次密码不一致");
    if (!form.reportValidity()) return;
    const registration = Object.fromEntries(["username", "displayName", "email", "emailCode", "password", "confirmPassword"]
      .map((key) => [key, element(key).value]));
    registration.agreedToTerms = element("agreedToTerms").checked;
    busy = true; fields.disabled = true;
    rememberRequest(crypto.randomUUID()); lastState = "UNKNOWN";
    message("正在提交注册请求，请勿重复提交…");
    try { await showResult(await post("/signup", { requestId, token, registration })); }
    catch (error) {
      if ([400, 401, 403, 404, 409, 415].includes(error.status)) {
        rememberRequest(null); lastState = null; fields.disabled = false; message(error.message, true);
      } else {
        element("check-result").hidden = false;
        message(error.message + "\n注册结果待核对，请保留原请求编号，不要重新注册。", true);
      }
    } finally {
      element("password").value = ""; element("confirmPassword").value = ""; element("emailCode").value = "";
      busy = false;
    }
  });
  element("confirmPassword").addEventListener("input", () => element("confirmPassword").setCustomValidity(""));
  element("password").addEventListener("input", () => element("confirmPassword").setCustomValidity(""));
  element("send-code").addEventListener("click", async () => {
    if (!element("email").reportValidity() || !nativeCsrf?.headerName || !nativeCsrf?.token) return;
    const button = element("send-code"); button.disabled = true;
    try {
      // Halo owns email validation and the IP rate limiter for this native endpoint.
      const response = await fetch("/signup/send-email-code", { method: "POST", credentials: "same-origin", cache: "no-store",
        headers: { "Content-Type": "application/json", [nativeCsrf.headerName]: nativeCsrf.token },
        body: JSON.stringify({ email: element("email").value }) });
      if (!response.ok) throw new Error(await responseMessage(response));
      element("code-status").textContent = "验证码请求已提交，请检查邮箱。";
      sendTimer = setTimeout(() => { button.disabled = false; }, 60000);
    } catch (error) { element("code-status").textContent = error.message; button.disabled = false; }
  });
  element("check-result").addEventListener("click", check);
  element("reload").addEventListener("click", initialize);
  addEventListener("pagehide", () => { clearTimeout(sendTimer); });
  async function initialize() {
    element("reload").hidden = true;
    if (!/^[A-Za-z0-9_-]{43}$/.test(token) || fragment.length > 2 || (requestId && !/^[0-9a-f-]{36}$/.test(requestId))) {
      message("邀请链接格式无效，请使用邀请人提供的完整链接。", true); return;
    }
    rememberRequest(requestId);
    if (requestId) { await check(); return; }
    try { await session(); await context(); }
    catch (error) { message(error.message, true); element("reload").hidden = false; }
  }
  initialize();
})();
