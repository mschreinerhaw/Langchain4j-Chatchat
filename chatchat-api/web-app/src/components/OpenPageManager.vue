<template>
  <section class="open-page-manager" aria-label="页面开放管理" :aria-busy="busy">
    <p v-if="error" class="auth-feedback open-page-feedback" data-tone="danger" role="alert">{{ error }}</p>

    <section v-if="!draft" class="auth-card open-page-card">
      <header class="open-page-card-header">
        <div class="open-page-heading">
          <span class="open-page-icon"><PanelTop :size="20" aria-hidden="true" /></span>
          <div>
            <h2>开放应用</h2>
            <p>管理可嵌入第三方门户的页面及访问权限。</p>
          </div>
        </div>
        <button class="auth-button auth-button-primary" type="button" :disabled="busy" @click="edit()">
          <Plus :size="16" aria-hidden="true" />新建应用
        </button>
      </header>

      <div v-if="applications.length" class="open-page-table-scroll">
        <table class="open-page-table">
          <thead>
            <tr><th scope="col">应用</th><th scope="col">开放页面</th><th scope="col">嵌入来源</th><th scope="col">状态</th><th scope="col">操作</th></tr>
          </thead>
          <tbody>
            <tr v-for="application in applications" :key="application.code">
              <th scope="row">
                <strong>{{ application.settings.name }}</strong>
                <code>{{ application.code }}</code>
              </th>
              <td>{{ workspaceName(application.settings.workspace) }}</td>
              <td class="open-page-origin">{{ application.settings.portalOrigin }}</td>
              <td><span class="open-page-status" :data-enabled="application.settings.enabled">{{ application.settings.enabled ? '已启用' : '已停用' }}</span></td>
              <td class="open-page-row-actions">
                <button type="button" class="auth-button auth-button-text" :disabled="busy" @click="edit(application)">配置及接入<ChevronRight :size="15" aria-hidden="true" /></button>
                <button type="button" class="auth-button auth-button-text open-page-danger" :disabled="busy" @click="remove(application)">删除</button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-else-if="busy" class="open-page-empty" role="status">正在加载开放应用…</div>
      <div v-else-if="!error" class="open-page-empty">
        <span class="open-page-empty-icon"><PanelTop :size="24" aria-hidden="true" /></span>
        <h3>暂无开放应用</h3>
        <p>新建应用后，即可为指定门户配置开放页面和访问权限。</p>
      </div>
    </section>

    <template v-else>
      <header class="open-page-editor-header">
        <div class="open-page-editor-title">
          <button type="button" class="auth-button open-page-back" :disabled="busy" aria-label="返回开放应用" @click="closeEditor">
            <ArrowLeft :size="18" aria-hidden="true" />
          </button>
          <div>
            <h2>{{ selected ? selected.settings.name : '新建开放应用' }}</h2>
            <p v-if="selected"><code>{{ selected.code }}</code></p>
            <p v-else>配置页面、本地身份和允许嵌入的门户。</p>
          </div>
        </div>
        <span v-if="selected" class="open-page-status" :data-enabled="selected.settings.enabled">{{ selected.settings.enabled ? '已启用' : '已停用' }}</span>
      </header>

      <section v-if="issued" class="open-page-secret" aria-labelledby="open-page-secret-label">
        <KeyRound :size="19" aria-hidden="true" />
        <div class="open-page-secret-main">
          <h3 id="open-page-secret-label">应用密钥</h3>
          <p>密钥仅在此处展示，请保存在门户后端。</p>
          <div class="open-page-copy-row">
            <input ref="secretInput" :value="issued" readonly aria-label="应用密钥" @focus="$event.target.select()" />
            <button type="button" class="auth-button" @click="copyValue('secret')">
              <Copy :size="15" aria-hidden="true" />{{ copied === 'secret' ? '已复制' : '复制密钥' }}
            </button>
          </div>
        </div>
        <button type="button" class="auth-button auth-button-text open-page-icon-button" aria-label="关闭密钥展示" @click="issued = ''"><X :size="18" aria-hidden="true" /></button>
      </section>

      <nav v-if="selected" class="open-page-tabs" aria-label="开放应用详情">
        <button type="button" :aria-pressed="panel === 'settings'" @click="panel = 'settings'"><Settings2 :size="16" aria-hidden="true" />应用配置</button>
        <button type="button" :aria-pressed="panel === 'integration'" @click="panel = 'integration'"><CodeXml :size="16" aria-hidden="true" />接入信息</button>
      </nav>

      <form v-if="panel === 'settings'" class="open-page-editor" @submit.prevent="save">
        <div class="open-page-primary">
          <section class="auth-card open-page-form-section" aria-labelledby="open-page-basics">
            <header class="open-page-section-header">
              <PanelTop :size="18" aria-hidden="true" /><h3 id="open-page-basics">应用信息</h3>
            </header>
            <div class="open-page-form-grid">
              <label class="auth-field">
                <span>应用名称</span><input v-model.trim="draft.name" maxlength="120" placeholder="例如，业务门户智能助手" required />
              </label>
              <label class="auth-field">
                <span>应用编码</span><input v-model.trim="code" pattern="[a-z][a-z0-9\-]{0,62}" placeholder="partner-chat" :readonly="!!selected" required />
                <small v-if="!selected">小写字母开头，可使用数字和短横线。</small>
              </label>
              <label class="auth-field">
                <span>开放页面</span>
                <select v-model="draft.workspace"><option value="zhice">智能对话</option><option value="business">业务工作空间</option></select>
              </label>
              <label class="auth-field">
                <span>允许嵌入的门户来源</span>
                <input v-model.trim="draft.portalOrigin" type="url" placeholder="https://portal.example.com" required />
                <small>填写 HTTP 或 HTTPS 来源，非默认端口需写明。</small>
              </label>
            </div>
          </section>

          <section class="auth-card open-page-form-section" aria-labelledby="open-page-authorization">
            <header class="open-page-section-header">
              <ShieldCheck :size="18" aria-hidden="true" /><h3 id="open-page-authorization">本地身份与授权</h3>
            </header>
            <div class="open-page-form-grid">
              <label class="auth-field">
                <span>本地租户</span>
                <select v-model="draft.tenantId" :disabled="tenantLoading" required @change="selectTenant">
                  <option value="" disabled>选择租户</option>
                  <option v-for="tenant in tenants" :key="tenant.id" :value="tenant.id">{{ tenant.tenantName || tenant.id }}</option>
                </select>
              </label>
              <label class="auth-field">
                <span>本地用户</span>
                <select v-model="draft.userId" :disabled="!draft.tenantId || tenantLoading || !users.length" required @change="selectUser">
                  <option value="" disabled>{{ tenantLoading ? '正在加载用户…' : draft.tenantId && !users.length ? '暂无可用用户' : '选择用户' }}</option>
                  <option v-for="user in users" :key="user.id" :value="user.id">{{ user.displayName || user.username }}（{{ user.username }}）</option>
                </select>
              </label>
            </div>
            <div class="open-page-authorization-groups">
              <fieldset class="open-page-fieldset">
                <legend>本地租户角色组</legend>
                <p v-if="roles.length && !draft.userId" class="open-page-field-empty">选择本地用户后可勾选其已分配的角色组。</p>
                <div v-if="roles.length" class="open-page-choices">
                  <label v-for="role in roles" :key="role.id" class="open-page-choice" :class="{ 'open-page-choice-disabled': !role.selectable }">
                    <input v-model="draft.roleIds" type="checkbox" :value="role.id" :disabled="!role.selectable" />
                    <span>{{ role.roleName }}<small v-if="role.unavailable">{{ role.unavailable }}</small></span>
                  </label>
                </div>
                <p v-else class="open-page-field-empty">{{ tenantLoading ? '正在加载角色组…' : draft.tenantId ? '当前租户暂无角色组。' : '请选择本地租户。' }}</p>
              </fieldset>
              <fieldset class="open-page-fieldset">
                <legend>授权范围</legend>
                <div v-if="permissions.length" class="open-page-choices open-page-permissions">
                  <label v-for="permission in permissions" :key="permission" class="open-page-choice">
                    <input v-model="draft.permissionCodes" type="checkbox" :value="permission" />
                    <span>{{ permissionName(permission) }}<code>{{ permission }}</code></span>
                  </label>
                </div>
                <p v-else class="open-page-field-empty">{{ draft.userId ? '当前用户暂无可授权权限。' : '选择本地用户后显示可授权权限。' }}</p>
              </fieldset>
            </div>
          </section>
        </div>

        <aside class="open-page-secondary" aria-label="嵌入和启用设置">
          <section class="auth-card open-page-form-section">
            <header class="open-page-section-header"><LayoutPanelTop :size="18" aria-hidden="true" /><h3>嵌入式布局</h3></header>
            <div class="open-page-switches">
              <label class="open-page-switch-row"><span>隐藏平台导航</span><input v-model="draft.layout.hideNavigation" role="switch" type="checkbox" /></label>
              <label class="open-page-switch-row"><span>隐藏侧栏</span><input v-model="draft.layout.hideSidebar" role="switch" type="checkbox" /></label>
              <label class="open-page-switch-row"><span>隐藏退出按钮</span><input v-model="draft.layout.hideLogout" role="switch" type="checkbox" /></label>
            </div>
          </section>
          <section class="auth-card open-page-form-section">
            <header class="open-page-section-header"><KeyRound :size="18" aria-hidden="true" /><h3>访问设置</h3></header>
            <div class="open-page-access">
              <label class="auth-field">
                <span>Token 有效期</span>
                <span class="open-page-unit"><input v-model.number="draft.ttlSeconds" type="number" min="30" max="900" required /><span>秒</span></span>
                <small>取值范围为 30–900 秒。</small>
              </label>
              <label class="open-page-switch-row"><span>启用应用</span><input v-model="draft.enabled" role="switch" type="checkbox" /></label>
            </div>
          </section>
        </aside>

        <div class="open-page-action-bar">
          <button v-if="selected?.settings.enabled" type="button" class="auth-button open-page-danger" :disabled="busy" @click="action('disable')">停用应用</button>
          <div class="open-page-save-actions">
            <button type="button" class="auth-button" :disabled="busy" @click="closeEditor">取消</button>
            <button type="submit" class="auth-button auth-button-primary" :disabled="busy">{{ busy ? '处理中…' : selected ? '保存修改' : '创建应用' }}</button>
          </div>
        </div>
      </form>

      <section v-else-if="selected" class="auth-card open-page-integration">
        <header class="open-page-card-header">
          <div><h3>门户接入</h3><p>门户后端申请短期 Token，再通过 postMessage 将其传给 iframe。</p></div>
          <button type="button" class="auth-button" :disabled="busy" @click="action('reset-secret')"><KeyRound :size="15" aria-hidden="true" />重置密钥</button>
        </header>
        <div class="open-page-integration-body">
          <div class="open-page-integration-meta">
            <label class="auth-field"><span>App ID</span><input ref="appIdInput" :value="selected.appId" readonly @focus="$event.target.select()" /></label>
            <button type="button" class="auth-button" @click="copyValue('appId')"><Copy :size="15" aria-hidden="true" />{{ copied === 'appId' ? '已复制' : '复制 App ID' }}</button>
          </div>
          <div class="open-page-code-list">
            <section class="open-page-code">
              <header><label for="open-page-token-example">Token 请求示例</label><button type="button" class="auth-button auth-button-text" @click="copyValue('token')"><Copy :size="15" aria-hidden="true" />{{ copied === 'token' ? '已复制' : '复制' }}</button></header>
              <textarea id="open-page-token-example" ref="tokenInput" :value="tokenExample" rows="13" spellcheck="false" readonly />
            </section>
            <section class="open-page-code">
              <header><label for="open-page-portal-example">iframe 与消息示例</label><button type="button" class="auth-button auth-button-text" @click="copyValue('portal')"><Copy :size="15" aria-hidden="true" />{{ copied === 'portal' ? '已复制' : '复制' }}</button></header>
              <textarea id="open-page-portal-example" ref="portalInput" :value="portalExample" rows="13" spellcheck="false" readonly />
            </section>
          </div>
        </div>
      </section>
      <p v-if="copyNotice" class="open-page-copy-notice" role="status">{{ copyNotice }}</p>
    </template>
    <AppConfirmDialog v-if="confirmation" v-bind="confirmation"
      @confirm="settleConfirmation(true)" @cancel="settleConfirmation(false)" />
  </section>
</template>

<script src="../js/components/OpenPageManager.js"></script>
