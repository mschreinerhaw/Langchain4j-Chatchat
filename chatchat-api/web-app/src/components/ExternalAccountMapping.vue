<template>
  <section class="auth-mapping" aria-label="外部账号映射">
    <div class="auth-card">
      <header class="auth-card-heading">
        <div><h2>外部账号映射</h2><p>选择认证源和本地账号，再绑定对接系统的用户标识。登录后沿用本地账号权限。</p></div>
      </header>
      <div v-if="!providers.length" class="auth-empty">
        <span class="auth-empty-icon"><UsersRound :size="25" aria-hidden="true" /></span>
        <strong>暂无可用认证源</strong>
        <p>请先在「认证源」中新建对接配置。</p>
      </div>
      <form v-else class="auth-form-grid auth-mapping-options" @submit.prevent="search()">
        <label class="auth-field">认证源
          <select v-model="code" :disabled="busy" @change="selectSource">
            <option value="">请选择认证源</option>
            <option v-for="item in providers" :key="item.code" :value="item.code">
              {{ item.draft.name }}（{{ item.code }}）
            </option>
          </select>
        </label>
        <label class="auth-field">查找本地账号
          <input v-model.trim="query" maxlength="128" placeholder="账号、姓名或本地用户 ID" :disabled="!source" />
        </label>
        <button type="submit" class="auth-button auth-button-primary" :disabled="!source || busy">查询账号</button>
      </form>
    </div>

    <p v-if="error" class="auth-feedback" data-tone="danger" role="alert">{{ error }}</p>
    <div v-if="source" class="auth-mapping-layout">
      <section class="auth-card">
        <header class="auth-card-heading"><h3>本地账号</h3></header>
        <div v-if="accounts?.items.length" class="auth-table-scroll">
          <table class="auth-table">
            <thead><tr><th>本地账号</th><th>姓名</th><th>操作</th></tr></thead>
            <tbody><tr v-for="account in accounts.items" :key="account.id">
              <td>{{ account.username }}</td><td>{{ account.displayName }}</td>
              <td><button type="button" class="auth-button auth-button-text" :aria-pressed="selected?.id === account.id" @click="selected = account">管理映射</button></td>
            </tr></tbody>
          </table>
        </div>
        <p v-else class="auth-empty">{{ busy ? '正在查询…' : '没有找到符合条件的本地账号。' }}</p>
        <div v-if="accounts && (page || accounts.hasNext)" class="auth-actions auth-card-footer">
          <button type="button" class="auth-button" :disabled="!page || busy" @click="search(page - 1, submitted)">上一页</button>
          <button type="button" class="auth-button" :disabled="!accounts.hasNext || busy" @click="search(page + 1, submitted)">下一页</button>
        </div>
      </section>
      <section v-if="selected" class="auth-card" aria-label="所选本地账号">
        <header class="auth-card-heading">
          <div><h3>{{ selected.displayName }}（{{ selected.username }}）</h3><p class="auth-binding-meta">本地用户 ID {{ selected.id }}</p></div>
        </header>
        <ExternalIdentityBindings :key="code + '/' + selected.id" :user-id="selected.id" :tenant-id="selected.tenantId"
                                  :provider-code="code" :available-providers="providers" />
      </section>
    </div>
  </section>
</template>

<script src="../js/components/ExternalAccountMapping.js"></script>
