<template>
  <section class="auth-binding-pane" aria-label="外部身份绑定">
    <p v-if="error" class="auth-binding-empty" role="alert">{{ error }}</p>
    <div v-if="items.length" class="auth-table-scroll">
    <table class="system-data-table auth-table">
      <thead><tr><th>认证源</th><th>外部用户 ID</th><th>状态</th><th>最近登录</th><th>操作</th></tr></thead>
      <tbody><tr v-for="item in items" :key="item.id">
        <td>{{ sourceNames.get(item.providerCode) || item.providerCode }}</td>
        <td>{{ item.externalUserId }}</td><td>{{ item.enabled ? '启用' : '停用' }}</td>
        <td>{{ item.lastLoginAt ? new Date(item.lastLoginAt * 1000).toLocaleString() : '从未登录' }}</td>
        <td>
          <button type="button" class="secondary-button" :disabled="busy" @click="edit(item)">编辑</button>
          <button type="button" class="ghost-button" :disabled="busy" @click="remove(item)">解绑</button>
        </td>
      </tr></tbody>
    </table>
    </div>
    <p v-else-if="loaded" class="auth-binding-empty">当前账户没有外部身份绑定。</p>
    <div v-if="loaded && sources.length" class="entity-form auth-form-grid auth-binding-toolbar">
      <label v-if="!providerCode" class="auth-field">认证源
        <select v-model="draft.code" :disabled="Boolean(draft.id)">
          <option value="">选择认证源</option>
          <option v-for="source in sources" :key="source.code" :value="source.code">{{ source.draft.name }}</option>
        </select>
      </label>
      <label class="auth-field">对接系统用户标识<input v-model="draft.externalId" maxlength="255" /></label>
      <label class="auth-checkbox"><input v-model="draft.enabled" type="checkbox" />启用绑定</label>
      <div class="full-span auth-field-wide auth-actions">
        <button type="button" class="primary-button auth-button auth-button-primary" :disabled="busy" @click="save">{{ draft.id ? '保存绑定' : '新增绑定' }}</button>
        <button v-if="draft.id" type="button" class="ghost-button auth-button" @click="draft = blank()">取消编辑</button>
      </div>
    </div>
    <p v-else-if="loaded" class="auth-binding-empty">请先为该用户所在租户配置认证源。</p>
  </section>
</template>

<script src="../js/components/ExternalIdentityBindings.js"></script>
