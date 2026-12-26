<template>
  <main class="login-view">
    <header class="login-brand" aria-label="灵动智策 LingDong Insight">
      <img src="/lingdong-insight-logo.svg" alt="灵动智策 LingDong Insight" />
    </header>

    <section class="login-shell" aria-label="灵动智策登录首页">
      <div class="login-hero" aria-hidden="true">
        <img src="/insight-login.webp" alt="" fetchpriority="high" />
      </div>

      <section class="login-card" aria-labelledby="login-title">
        <div class="login-card-head">
          <h2 id="login-title">欢迎登录</h2>
          <p>基于数据、知识与 AI 的企业智能洞察与决策平台</p>
        </div>

        <form v-if="portalProviderCode === null && policy?.localAllowed" class="login-form" @submit.prevent="submitLogin">
          <label class="login-field">
            <span class="field-label">账号</span>
            <span class="field-control">
              <UserRound :size="18" />
              <input
                v-model.trim="form.username"
                type="text"
                autocomplete="username"
                placeholder="请输入企业账号"
              />
            </span>
          </label>

          <label class="login-field">
            <span class="field-label">密码</span>
            <span class="field-control">
              <LockKeyhole :size="18" />
              <input
                v-model="form.password"
                type="password"
                autocomplete="current-password"
                placeholder="请输入登录密码"
              />
            </span>
          </label>

          <label class="login-field">
            <span class="field-label captcha-label">验证码
              <small v-if="captchaSeconds" class="captcha-time">{{ captchaSeconds }} 秒后过期</small>
            </span>
            <span class="captcha-row">
              <span class="field-control">
                <BadgeCheck :size="18" />
                <input
                  v-model.trim="form.captcha"
                  type="text"
                  autocomplete="off"
                  maxlength="4"
                  :disabled="!captchaPng || loading"
                  placeholder="输入验证码"
                />
              </span>
              <button
                type="button"
                class="captcha-code"
                title="看不清？点击刷新验证码"
                aria-label="刷新图片验证码"
                :disabled="captchaLoading || loading"
                @click="error = ''; refreshCaptcha()"
              >
                <img v-if="captchaPng" :src="'data:image/png;base64,' + captchaPng" alt="图片验证码" />
                <span v-else class="captcha-time">{{ captchaLoading ? "加载中…" : captchaDeadline ? "已过期，点击刷新" : "点击重试" }}</span>
              </button>
            </span>
          </label>

          <div class="login-row">
            <label class="login-option">
              <input v-model="form.rememberAccount" type="checkbox" />
              <span>记住账号</span>
            </label>
            <span class="login-admin-tip">忘记密码请联系管理员</span>
          </div>

          <button class="login-submit" type="submit" :disabled="loading">
            <LogIn :size="18" />
            <span>{{ loading ? "登录中..." : "进入灵动工作台" }}</span>
          </button>
        </form>

        <form v-if="portalProviderCode === null && policy?.providers.length" class="login-form" @submit.prevent="submitExternal">
          <label class="login-field">
            <span class="field-label">第三方认证源</span>
            <select v-model="providerCode" required :disabled="loading" @change="credential = ''">
              <option v-for="source in policy.providers" :key="source.code" :value="source.code">{{ source.name }}</option>
            </select>
          </label>
          <label v-if="selectedProvider?.protocol !== 'OIDC'" class="login-field">
            <span class="field-label">{{ selectedProvider?.protocol === "SESSION_TOKEN" ? "会话 Token" : "一次性登录凭证" }}</span>
            <span class="field-control">
              <input v-model.trim="credential" type="password" autocomplete="off" maxlength="8192" required />
            </span>
          </label>
          <button class="login-submit" type="submit" :disabled="loading">第三方登录</button>
        </form>
        <p v-else-if="portalProviderCode === null && policy && !policy.localAllowed" class="login-error">第三方认证源暂不可用，请联系管理员。</p>
        <div v-if="portalProviderCode !== null" class="login-form">
          <p v-if="loading" role="status">正在校验对接系统账号…</p>
          <button v-if="error && policy" type="button" class="secondary-button" :disabled="loading" @click="submitPortalLogin">重试门户登录</button>
          <button type="button" class="secondary-button" @click="$emit('cancel-portal-login')">返回灵动智策</button>
        </div>
        <p v-if="error" class="login-error" role="alert">{{ error }}</p>
        <button v-if="error && !policy" type="button" class="secondary-button" @click="resumeLogin">重新读取登录策略</button>

        <ul class="login-card-foot">
          <li>企业数据全程权限控制</li>
          <li>所有操作均记录审计日志</li>
          <li>支持统一身份认证</li>
        </ul>
      </section>
    </section>

    <footer class="login-footer"
      >© 1996-2026 LingDong by Apexsoft Technology. All Rights Reserved.</footer
    >
  </main>
</template>

<script src="../js/views/LoginView.js"></script>
