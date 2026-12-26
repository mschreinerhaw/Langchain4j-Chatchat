import { BadgeCheck, LockKeyhole, LogIn, UserRound } from "@lucide/vue";
import "../../styles/pages/login.css";
import { beginOidc, finishOidc, takeOidcCallback } from "../../services/oidcBrowser";
import { receivePortalToken } from "../../services/portalLogin";
import { fetchLoginCaptcha, fetchLoginOptions, loginEnterprise, loginExternal } from "../../services/api";

const REMEMBER_KEY = "chatchat.login.remember";
export default {
  name: "LoginView",
  components: {
    BadgeCheck,
    LockKeyhole,
    LogIn,
    UserRound
  },
  props: { portalProviderCode: { type: String, default: null } },
  emits: ["login-success", "cancel-portal-login"],
  data() {
    return {
      loading: false,
      policy: null,
      providerCode: "",
      credential: "",
      portalAbort: null,
      error: "",
      challengeId: null,
      captchaPng: "",
      captchaLoading: false,
      captchaDeadline: 0,
      captchaSeconds: 0,
      captchaTimer: null,
      disposed: false,
      form: {
        username: "",
        password: "",
        captcha: "",
        rememberAccount: false
      }
    };
  },
  computed: {
    selectedProvider() {
      return this.policy?.providers.find(source => source.code === this.providerCode);
    }
  },
  mounted() {
    this.restoreRememberedLogin();
    this.resumeLogin();
  },
  beforeUnmount() {
    this.disposed = true;
    clearInterval(this.captchaTimer);
    this.portalAbort?.abort();
  },
  methods: {
    async resumeLogin() {
      const callback = takeOidcCallback(false);
      await this.loadLoginOptions();
      if (this.portalProviderCode !== null) {
        await this.submitPortalLogin();
        return;
      }
      if (!callback) return;
      this.loading = true;
      try {
        this.completeLogin(await finishOidc(callback));
      } catch (error) {
        this.error = error.message;
      } finally {
        this.loading = false;
      }
    },
    async loadLoginOptions() {
      try {
        const policy = await fetchLoginOptions();
        this.policy = policy;
        this.providerCode = policy.providers.find(source => source.code === policy.defaultProvider)?.code
          || policy.providers[0]?.code || "";
        this.error = "";
        if (policy.localAllowed && this.portalProviderCode === null) this.refreshCaptcha();
      } catch (error) {
        this.error = error.message || "无法读取登录策略";
      }
    },
    async submitPortalLogin() {
      const source = this.policy?.providers.find(provider => provider.code === this.portalProviderCode);
      if (!source || source.protocol !== "SESSION_TOKEN" || !source.portalOrigin) {
        this.error = "此认证源尚未启用门户登录";
        return;
      }
      this.loading = true;
      this.error = "";
      this.portalAbort?.abort();
      const controller = new AbortController();
      this.portalAbort = controller;
      try {
        const credential = await receivePortalToken(source, controller.signal);
        const session = await loginExternal({ providerCode: source.code, credential }, controller.signal);
        if (!controller.signal.aborted) this.completeLogin(session);
      } catch (error) {
        if (!controller.signal.aborted) this.error = error.message || "门户登录失败";
      } finally {
        if (this.portalAbort === controller) {
          this.portalAbort = null;
          this.loading = false;
        }
      }
    },
    async submitExternal() {
      this.loading = true;
      this.error = "";
      const credential = this.credential;
      this.credential = "";
      try {
        if (this.selectedProvider?.protocol === "OIDC") {
          await beginOidc(this.providerCode);
          return;
        }
        const session = await loginExternal({ providerCode: this.providerCode, credential });
        this.completeLogin(session);
      } catch (error) {
        this.error = error.message || "第三方认证失败";
      } finally {
        this.loading = false;
      }
    },
    completeLogin(session) {
      const hash = this.policy?.landingPath?.split("#")[1];
      if (["", "#login", "#/login"].includes(window.location.hash) && hash) {
        window.history.replaceState(null, "", "#" + hash);
      }
      this.$emit("login-success", session);
    },
    restoreRememberedLogin() {
      try {
        const remembered = JSON.parse(localStorage.getItem(REMEMBER_KEY) || "null");
        if (!remembered) {
          return;
        }
        this.form.username = remembered.username || this.form.username;
        this.form.password = "";
        this.form.rememberAccount = true;
      } catch (error) {
        localStorage.removeItem(REMEMBER_KEY);
      }
    },
    updateCaptchaTime() {
      this.captchaSeconds = Math.max(0, Math.ceil((this.captchaDeadline - Date.now()) / 1000));
      if (!this.captchaSeconds) {
        clearInterval(this.captchaTimer);
        this.form.captcha = "";
        this.captchaPng = "";
      }
    },
    async refreshCaptcha() {
      if (this.disposed || this.captchaLoading) return;
      clearInterval(this.captchaTimer);
      this.captchaLoading = true;
      this.captchaDeadline = 0;
      this.captchaPng = "";
      this.captchaSeconds = 0;
      this.form.captcha = "";
      const started = Date.now();
      try {
        const challenge = await fetchLoginCaptcha(this.challengeId);
        if (this.disposed) return;
        this.challengeId = challenge.id;
        this.captchaPng = challenge.png;
        this.captchaDeadline = started + challenge.expiresInSeconds * 1000;
        this.captchaTimer = setInterval(() => this.updateCaptchaTime(), 1000);
        this.updateCaptchaTime();
      } catch {
        this.error = "验证码加载失败，请点击重试";
      } finally {
        this.captchaLoading = false;
      }
    },
    syncRememberedLogin() {
      if (this.form.rememberAccount) {
        localStorage.setItem(REMEMBER_KEY, JSON.stringify({
          username: this.form.username
        }));
        return;
      }
      localStorage.removeItem(REMEMBER_KEY);
    },
    async submitLogin() {
      if (!this.form.username || !this.form.password) {
        this.error = "请输入账号和密码";
        return;
      }
      if (this.loading || this.captchaLoading) return;
      this.updateCaptchaTime();
      if (!this.captchaPng) {
        this.error = "验证码已过期，请点击刷新";
        return;
      }
      if (!this.form.captcha) {
        this.error = "请输入验证码";
        return;
      }
      this.loading = true;
      this.error = "";
      try {
        const session = await loginEnterprise({
          username: this.form.username,
          challengeId: this.challengeId,
          captcha: this.form.captcha,
          password: this.form.password
        });
        this.syncRememberedLogin();
        this.completeLogin(session);
      } catch (error) {
        this.error = error.message || "登录失败";
        this.refreshCaptcha();
      } finally {
        this.loading = false;
      }
    }
  }
};
