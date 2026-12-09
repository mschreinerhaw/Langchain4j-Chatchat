<template>
  <section class="auth-card">
    <header class="auth-card-heading">
      <h2>开放应用</h2>
      <button class="auth-button auth-button-primary" type="button" :disabled="busy" @click="edit()">新建应用</button>
    </header>
    <p v-if="error" class="auth-feedback" data-tone="danger" role="alert">{{ error }}</p>
    <div v-if="issued" class="auth-card">
      <h3>应用密钥</h3>
      <p>本次可复制。将密钥保存在门户后端。</p>
      <input :value="issued" readonly aria-label="应用密钥" @focus="$event.target.select()" />
      <button type="button" class="auth-button" @click="issued = ''">关闭密钥展示</button>
    </div>
    <table v-if="applications.length" class="auth-table">
      <thead><tr><th>应用</th><th>编码</th><th>状态</th><th>操作</th></tr></thead>
      <tbody>
        <tr v-for="application in applications" :key="application.code">
          <td>{{ application.settings.name }}</td><td>{{ application.code }}</td>
          <td>{{ application.settings.enabled ? '已启用' : '已停用' }}</td>
          <td><button type="button" class="auth-button" :disabled="busy" @click="edit(application)">配置及接入</button></td>
        </tr>
      </tbody>
    </table>
    <p v-else-if="!busy">暂无开放应用。</p>
    <form v-if="draft" class="auth-card" @submit.prevent="save">
      <div class="auth-form-grid">
        <label class="auth-field">应用名称<input v-model.trim="draft.name" maxlength="120" required /></label>
        <label class="auth-field">应用编码<input v-model.trim="code" pattern="[a-z][a-z0-9-]{0,62}" :readonly="!!selected" required /></label>
        <label class="auth-field">开放页面
          <select v-model="draft.workspace"><option value="zhice">智能对话</option><option value="business">业务工作空间</option></select>
        </label>
        <label class="auth-field">本地租户
          <select v-model="draft.tenantId" required @change="selectTenant"><option value="" disabled>选择租户</option>
            <option v-for="tenant in tenants" :key="tenant.id" :value="tenant.id">{{ tenant.name }}</option>
          </select>
        </label>
        <label class="auth-field">本地用户
          <select v-model="draft.userId" required @change="selectUser"><option value="" disabled>选择用户</option>
            <option v-for="user in users" :key="user.id" :value="user.id">{{ user.displayName || user.username }}（{{ user.username }}）</option>
          </select>
        </label>
        <label class="auth-field">嵌入来源<input v-model.trim="draft.portalOrigin" type="url" placeholder="https://portal.example.com" required /></label>
        <label class="auth-field">Token 有效期（秒）<input v-model.number="draft.ttlSeconds" type="number" min="30" max="900" required /></label>
        <fieldset class="auth-field"><legend>关联角色</legend>
          <label v-for="role in roles" :key="role.id"><input v-model="draft.roleIds" type="checkbox" :value="role.id" /> {{ role.roleName }}</label>
        </fieldset>
        <fieldset class="auth-field"><legend>授权范围</legend>
          <label v-for="permission in permissions" :key="permission"><input v-model="draft.permissionCodes" type="checkbox" :value="permission" /> {{ permission }}</label>
        </fieldset>
        <fieldset class="auth-field"><legend>嵌入式布局</legend>
          <label><input v-model="draft.layout.hideNavigation" type="checkbox" /> 隐藏导航</label>
          <label><input v-model="draft.layout.hideSidebar" type="checkbox" /> 隐藏侧栏</label>
          <label><input v-model="draft.layout.hideLogout" type="checkbox" /> 隐藏退出按钮</label>
        </fieldset>
        <label class="auth-field"><input v-model="draft.enabled" type="checkbox" /> 启用应用</label>
      </div>
      <div class="auth-actions">
        <button type="submit" class="auth-button auth-button-primary" :disabled="busy">保存</button>
        <button v-if="selected?.settings.enabled" type="button" class="auth-button" :disabled="busy" @click="action('disable')">停用</button>
        <button v-if="selected" type="button" class="auth-button" :disabled="busy" @click="action('reset-secret')">重置密钥</button>
        <button type="button" class="auth-button" :disabled="busy" @click="draft = null; issued = ''">关闭</button>
      </div>
      <details v-if="selected" open>
        <summary>接入信息</summary>
        <p>App ID {{ selected.appId }}</p>
        <p>向门户后端申请短期访问 Token，并将 Token 通过 postMessage 发给指定 iframe。长期密钥和续期凭证由门户后端保存。</p>
        <label class="auth-field">申请接口及请求示例<textarea :value="tokenExample" rows="9" readonly @focus="$event.target.select()" /></label>
        <label class="auth-field">iframe 与消息示例<textarea :value="portalExample" rows="12" readonly @focus="$event.target.select()" /></label>
      </details>
    </form>
  </section>
</template>

<script src="../js/components/OpenPageManager.js"></script>
