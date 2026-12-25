<template>
  <main class="login-page">

    <header class="login-topbar">
      <div class="login-brand-mini">
        <img
          class="login-product-logo"
          :src="`${publicPath}lingdong-nexus-logo.svg`"
          alt="灵动智联 LingDong Nexus"
        />
      </div>
      <span>Enterprise AI Capability Platform · v1.0.0</span>
    </header>

    <section class="login-shell">
      <section class="login-hero" aria-label="灵动智联平台能力">
        <p>统一管理数据、知识、工具与智能服务，让企业系统安全、可信地接入 AI Agent。</p>
        <img :src="publicPath + 'nexus-login.webp'" alt="" fetchpriority="high" />
      </section>

      <aside class="login-card">
        <div class="login-card-head">
          <img
            class="brand-mark product-mark large"
            :src="`${publicPath}lingdong-mark.svg`"
            alt=""
            aria-hidden="true"
          />
          <div>
            <h2>灵动智联</h2>
            <p>LingDong Nexus · 企业智能能力统一入口</p>
          </div>
        </div>

        <el-form class="login-form" label-position="top" @submit.prevent="submit">
          <el-form-item label="用户名">
            <el-input
              v-model.trim="username"
              autocomplete="username"
              size="large"
              placeholder="请输入用户名"
              required
            >
              <template #prefix
                ><el-icon><User /></el-icon
              ></template>
            </el-input>
          </el-form-item>
          <el-form-item label="密码">
            <el-input
              v-model="password"
              type="password"
              autocomplete="current-password"
              size="large"
              placeholder="请输入密码"
              show-password
              required
            >
              <template #prefix
                ><el-icon><Lock /></el-icon
              ></template>
            </el-input>
          </el-form-item>

          <el-form-item label="验证码">
            <div class="nexus-captcha">
              <el-input v-model.trim="captcha" autocomplete="off" maxlength="4"
                placeholder="输入验证码" aria-label="验证码" size="large" required>
                <template #prefix><el-icon><CircleCheck /></el-icon></template>
              </el-input>
              <button type="button" :disabled="refreshing || busy" @click="refreshCaptcha"
                aria-label="刷新图片验证码" title="看不清？点击刷新验证码">
                <img v-if="challenge" :src="challenge.image" alt="图片验证码" />
                <span v-else>{{ refreshing ? '加载中…' : '点击重试' }}</span>
              </button>
            </div>
          </el-form-item>

          <div class="login-options">
            <el-checkbox v-model="remember">记住登录</el-checkbox>
            <button class="login-link" type="button" @click="showHelp">忘记密码？</button>
          </div>

          <el-alert
            v-if="error"
            class="login-alert"
            type="error"
            :title="error"
            show-icon
            :closable="false"
          />
          <el-button
            class="login-submit"
            type="primary"
            size="large"
            native-type="submit"
            :loading="busy" :disabled="!challenge || refreshing"
          >
            登录
          </el-button>
        </el-form>
      </aside>
    </section>

    <footer class="login-copyright"
      >© 1996-2026 LingDong by Apexsoft Technology. All Rights Reserved.</footer
    >
  </main>
</template>

<script src="../scripts/views/LoginView.js"></script>
