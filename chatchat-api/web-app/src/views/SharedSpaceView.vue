<template>
  <section class="permission-console shared-space-console">
    <header class="permission-page-heading">
      <div>
        <nav aria-label="面包屑">{{ admin ? '权限管理 / 空间管理' : '用户空间 / 共享空间' }}</nav>
        <h1>{{ admin ? '空间管理' : '共享空间' }}</h1>
        <p>{{ admin ? '管理用户资产配额、共享空间、成员权限和文件。' : '查看已分配给你的共享文件。' }}</p>
      </div>
      <button v-if="!admin" class="ghost-button" type="button" @click="$emit('back')">返回用户空间</button>
      <button v-else-if="authorized && !platformAdmin" class="ghost-button" type="button" :disabled="busy" @click="logout">退出 Silo</button>
    </header>
    <p v-if="error" class="permission-notice error" role="alert">{{ error }}</p>
    <p v-if="notice" class="permission-notice" role="status">{{ notice }}</p>
    <p v-if="loading" role="status">正在读取空间信息…</p>
    <form v-else-if="admin && !authorized" class="shared-space-login" @submit.prevent="login">
      <h2>Silo 管理员登录</h2>
      <label>管理员账号<input v-model="credentials.accessKey" required autocomplete="username" maxlength="256" /></label>
      <label>管理员密码<input v-model="credentials.secretKey" required type="password" autocomplete="current-password" maxlength="1024" /></label>
      <button class="permission-primary" :disabled="busy" type="submit">登录</button>
    </form>
    <template v-else>
      <nav v-if="admin" class="permission-category-tabs" aria-label="空间管理类别">
        <button :class="{ active: area === 'spaces' }" :aria-pressed="area === 'spaces'" :disabled="busy" type="button" @click="switchArea('spaces')">共享空间</button>
        <button :class="{ active: area === 'files' }" :aria-pressed="area === 'files'" :disabled="busy" type="button" @click="switchArea('files')">文件管理</button>
        <button :class="{ active: area === 'quotas' }" :aria-pressed="area === 'quotas'" :disabled="busy" type="button" @click="switchArea('quotas')">用户配额</button>
      </nav>
      <div v-if="admin && area === 'files'" class="shared-space-row-actions" aria-label="文件来源">
        <button class="ghost-button" :class="{ 'permission-primary': fileSource === 'bucket' }" :aria-pressed="fileSource==='bucket'"
          :disabled="busy" @click="switchArea('files','bucket')">Silo 存储桶</button>
        <button class="ghost-button" :class="{ 'permission-primary': fileSource === 'shared' }" :aria-pressed="fileSource==='shared'"
          :disabled="busy" @click="switchArea('files','shared')">共享空间文件</button>
      </div>
      <SiloBucketView v-if="admin && area === 'files' && fileSource === 'bucket'" />
      <form v-else-if="area === 'quotas'" class="shared-space-detail personal-quota" @submit.prevent="savePersonal">
        <div class="shared-space-title">
          <h3>用户资产配额</h3>
          <button class="ghost-button" type="button" :disabled="busy || !quotaUser" @click="readPersonal">刷新用量</button>
        </div>
        <div class="shared-space-fields">
          <label>用户
            <select v-model="quotaUser" :disabled="busy" @change="readPersonal">
              <option value="">选择用户</option>
              <option v-for="user in users" :key="user.id" :value="user.id">{{ user.name }}</option>
            </select>
          </label>
        </div>
        <template v-if="personal">
          <div class="shared-space-title">
            <span>已用 {{ size(personal.usedBytes) }} / {{ size(personal.quotaBytes) }}</span>
            <span>剩余 {{ size(Math.max(0, personal.quotaBytes - personal.usedBytes)) }}</span>
          </div>
          <progress aria-label="资产空间使用量" :value="personal.usedBytes" :max="personal.quotaBytes"></progress>
          <div class="shared-space-fields">
            <label>调整配额<input v-model.number="personal.limit" type="number" step="any" min="0" :disabled="busy" required /></label>
            <label>单位<select :value="unit" :disabled="busy" @change="changeUnit"><option>GiB</option><option>MiB</option></select></label>
            <button class="permission-primary" type="submit" :disabled="busy || !!quotaError || proposed === personal.quotaBytes">保存配额</button>
          </div>
          <p v-if="quotaError" class="permission-notice error" role="alert">{{ quotaError }}</p>
          <small>保存后立即生效，已有文件保留。配额不能低于已用空间，最高 1 TiB。</small>
        </template>
      </form>
      <div v-else class="shared-space-layout">
        <aside class="shared-space-list" aria-label="共享空间列表">
          <button v-if="admin && area === 'spaces'" class="permission-primary" type="button" :disabled="busy" @click="startCreate">新建空间</button>
          <p v-if="!spaces.length">暂无共享空间</p>
          <button v-for="space in spaces" :key="space.id" type="button" class="shared-space-row"
            :class="{ selected: selected?.id === space.id }" :disabled="busy" @click="selectSpace(space)">
            <strong>{{ space.name }}</strong>
            <small>{{ space.archived ? '已归档' : size(space.usedBytes) + ' / ' + size(space.quotaBytes) }}</small>
          </button>
        </aside>
        <div class="shared-space-detail">
          <div v-if="area === 'files'" class="shared-space-title shared-space-file-heading">
            <h2>{{ admin ? '文件管理' : '共享文件' }}</h2>
            <button class="ghost-button" type="button" :disabled="busy" @click="refreshFiles">刷新</button>
          </div>
          <form v-if="admin && editing" class="shared-space-fields" @submit.prevent="saveSpace">
            <label>空间名称<input v-model.trim="editing.name" maxlength="100" required /></label>
            <label>配额（MiB）<input v-model.number="editing.limit" type="number" min="1" required /></label>
            <label v-if="selected"><span><input v-model="editing.archived" type="checkbox" /> 归档空间</span></label>
            <button class="permission-primary" :disabled="busy" type="submit">保存空间</button>
            <button class="ghost-button" type="button" @click="editing = null">取消</button>
          </form>
          <template v-if="selected">
            <div class="shared-space-title">
              <h2 v-if="area === 'spaces'">{{ selected.name }}</h2>
              <h3 v-else>{{ selected.name }}</h3>
              <div v-if="area === 'spaces' && !editing" class="shared-space-row-actions">
                <button class="ghost-button" type="button" :disabled="busy" @click="startEdit">编辑空间</button>
                <button class="ghost-button" type="button" :disabled="busy" @click="switchArea('files','shared')">管理文件</button>
              </div>
            </div>
            <template v-if="area === 'spaces'">
              <h3>成员管理</h3>
              <form class="shared-space-fields" @submit.prevent="assign">
                <label>用户<select v-model="memberUser" required>
                  <option value="">选择用户</option>
                  <option v-for="user in users" :key="user.id" :value="user.id">{{ user.name }}</option>
                </select></label>
                <label>权限<select v-model="memberAccess"><option value="READER">只读</option><option value="EDITOR">可编辑文件</option></select></label>
                <button class="permission-primary" :disabled="busy" type="submit">保存授权</button>
              </form>
              <div class="permission-table-wrap">
                <table class="permission-table">
                  <thead><tr><th>成员</th><th>权限</th><th>操作</th></tr></thead>
                  <tbody><tr v-for="member in members" :key="member.userId">
                    <td>{{ users.find(user => user.id === member.userId)?.name || member.userId }}</td>
                    <td>{{ member.access === 'EDITOR' ? '可编辑文件' : '只读' }}</td>
                    <td><button type="button" class="ghost-button" :disabled="busy" @click="revoke(member)">撤销授权</button></td>
                  </tr><tr v-if="!members.length"><td colspan="3">暂无成员</td></tr></tbody>
                </table>
              </div>
            </template>
            <template v-else>
              <nav class="permission-category-tabs" aria-label="文件视图">
                <button :class="{ active: tab === 'files' }" :aria-pressed="tab === 'files'" type="button" :disabled="busy" @click="switchTab('files')">文件</button>
                <button v-if="canEdit" :class="{ active: tab === 'trash' }" :aria-pressed="tab === 'trash'" type="button" :disabled="busy" @click="switchTab('trash')">回收站</button>
              </nav>
              <div v-if="canEdit && tab === 'files'" class="permission-toolbar">
                <button class="permission-primary" type="button" :disabled="busy" @click="fileInput.click()">上传文件</button>
                <input ref="fileInput" type="file" hidden @change="upload" />
              </div>
              <p v-if="tab === 'trash'">回收站文件仍计入存储配额，可恢复后继续使用。</p>
              <div class="permission-table-wrap">
                <table class="permission-table">
                  <thead><tr><th>文件</th><th>大小</th><th>上传时间</th><th>操作</th></tr></thead>
                  <tbody><tr v-for="file in files" :key="file.id">
                    <td :title="'SHA-256 ' + file.sha256">{{ file.name }}</td>
                    <td>{{ size(file.size) }}</td><td>{{ new Date(file.createdAt).toLocaleString('zh-CN') }}</td>
                    <td><div class="shared-space-row-actions">
                      <button v-if="tab === 'files'" class="ghost-button" type="button" :disabled="busy" @click="download(file)">下载</button>
                      <button v-if="canEdit" class="ghost-button" type="button" :disabled="busy" @click="changeFile(file)">
                        {{ tab === 'trash' ? '恢复' : '移入回收站' }}
                      </button>
                    </div></td>
                  </tr><tr v-if="!files.length"><td colspan="4">{{ busy ? '正在读取文件…' : tab === 'trash' ? '回收站为空' : '暂无文件' }}</td></tr></tbody>
                </table>
              </div>
              <div v-if="files.length || page > 1" class="shared-space-row-actions">
                <button type="button" class="ghost-button" :disabled="busy || page === 1" @click="changePage(-1)">上一页</button>
                <span>第 {{ page }} 页</span>
                <button type="button" class="ghost-button" :disabled="busy || files.length < 25" @click="changePage(1)">下一页</button>
              </div>
            </template>
          </template>
          <div v-else-if="!editing" class="shared-space-empty">
            <p v-if="spaces.length">请从列表选择要浏览的共享空间。</p>
            <p v-else>{{ admin ? '创建共享空间后，即可上传和管理文件。' : '你还没有可访问的共享空间。' }}</p>
            <button v-if="admin && area === 'files' && !spaces.length" class="permission-primary" type="button"
              :disabled="busy" @click="startCreate">新建共享空间</button>
          </div>
        </div>
      </div>
    </template>
  </section>
</template>

<script src="../js/views/SharedSpaceView.js"></script>
<style scoped src="../styles/pages/shared-space.css"></style>
