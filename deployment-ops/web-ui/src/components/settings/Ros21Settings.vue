<template>
  <section class="ros">
    <div class="heading">
      <div>
        <h2>Runtime OS · 本机维护</h2>
        <p class="muted">{{ data?.root || '/opt/ros21' }} · 首次安装请使用「部署发布」向导</p>
      </div>
      <button class="secondary" @click="refresh" :disabled="loading">刷新记录</button>
    </div>
    <div class="notice danger" role="alert" v-if="error || warning">{{ error || warning }}</div>
    <div class="grid-two">
      <PanelCard title="执行节点" description="仅维护执行链路，保留数据库、网关和数据卷。">
        <template #actions>
          <button class="secondary" :disabled="busy" @click="submit('inspect')">检查状态</button>
        </template>
        <div v-for="group in groups" :key="group[0]" class="group">
          <strong>{{ group[0] }}</strong>
          <div class="chips">
            <span
              v-for="name in group.slice(1)"
              :key="name"
              :class="tone(name)"
              :title="hint(name)"
            >
              {{ name }} · {{ hint(name) }}
            </span>
          </div>
        </div>
        <p class="muted">
          启动前重新加载 systemd 配置，按上方顺序逐组等待就绪。停机前请暂停提交任务。
        </p>
        <div class="actions">
          <button
            v-for="key in ['start', 'restart', 'stop']"
            :key="key"
            :class="{ primary: key === 'start', 'danger-button': key === 'stop' }"
            :disabled="busy"
            @click="ask(key)"
          >
            {{ labels[key] }}
          </button>
        </div>
      </PanelCard>
      <PanelCard
        title="离线增量更新"
        description="核对版本和校验值，预检通过后 30 分钟内可执行升级。"
      >
        <template v-if="release.digest">
          <h3>目标版本 · {{ release.version.slice(0, 9) }}</h3>
          <p class="muted">SHA-256</p>
          <code>{{ release.digest }}</code>
          <p>
            {{ valid ? '预检已通过' : '等待预检' }} ·
            {{ release.rollback ? '已有回退点' : '暂无回退点' }}
          </p>
        </template>
        <div class="notice" v-else>尚未登记更新包。请主机管理员使用可信 SHA-256 登记离线包。</div>
        <div class="actions">
          <button :disabled="busy || !release.digest" @click="submit('check')">更新预检</button>
          <button class="primary" :disabled="busy || !valid" @click="ask('apply')">
            应用更新
          </button>
          <button class="secondary" :disabled="busy || !release.rollback" @click="ask('rollback')">
            版本回退
          </button>
        </div>
      </PanelCard>
    </div>
    <PanelCard title="最近执行记录" description="每 5 秒自动刷新，关闭页面不会中断任务。">
      <div v-if="job.id" aria-live="polite">
        <div class="actions">
          <strong>{{ labels[job.action] }}</strong>
          <StateBadge :status="job.status" />
          <span class="muted">
            {{ job.actor }} · {{ new Date(job.started * 1000).toLocaleString() }} · {{ job.id }}
          </span>
        </div>
        <ol>
          <li v-for="step in job.steps" :key="step">{{ step }}</li>
        </ol>
        <p v-if="job.error" class="notice danger">{{ job.error }}</p>
      </div>
      <span v-else class="muted">暂无执行记录</span>
    </PanelCard>
    <dialog ref="dialog" aria-labelledby="confirm-ros">
      <h2 id="confirm-ros">确认{{ labels[pending] }}？</h2>
      <p>{{ impact[pending] }}</p>
      <div class="actions">
        <button class="secondary" autofocus @click="dialog.close()">取消</button>
        <button class="primary" :disabled="busy" @click="submit(pending)">确认{{ labels[pending] }}</button>
      </div>
    </dialog>
  </section>
</template>
<script setup>
  import { ref, computed } from 'vue';
  import { get, post } from '../../api/client';
  import { useResource } from '../../composables/useResource';
  import PanelCard from '../ui/PanelCard.vue';
  import StateBadge from '../ui/StateBadge.vue';
  const path = '/platform/ros21';
  const groups = [
    ['独立守护进程', 'executor-daemon'],
    ['执行器', 'executor1', 'executor2', 'studio-executor'],
    ['节点与恢复', 'node1', 'node2', 'recovery1', 'recovery2', 'studio'],
    ['任务处理', 'worker1', 'worker2'],
  ];
  const labels = {
    inspect: '检查状态',
    stop: '停止节点',
    start: '启动节点',
    restart: '重启节点',
    check: '更新预检',
    apply: '应用更新',
    rollback: '版本回退',
  };
  const impact = {
    stop: '将按任务处理、节点与恢复、Studio 与执行器、独立守护进程的顺序停止。停止后无法处理新任务。',
    restart: '将停止全部执行节点，重新加载 systemd 配置，再逐组启动。期间无法处理新任务。',
    start: '将重新加载 systemd 配置并启动执行节点，只使用本地镜像。',
    apply: '应用已预检的离线包。请确认已暂停提交任务，升级期间业务会短暂停服。',
    rollback: '恢复已登记更新包的上次备份配置和镜像，保留数据库当前内容。期间业务会短暂停服。',
  };
  const { data, error, loading, refresh } = useResource((signal) => get(path, signal), {
    interval: 5000,
  });
  const job = computed(() => data.value?.job || {}),
    release = computed(() => data.value?.release || {});
  const valid = computed(() => release.value.valid);
  const dialog = ref(),
    pending = ref(''),
    warning = ref(''),
    submitting = ref(false),
    digest = ref('');
  const busy = computed(
    () => !data.value || !!error.value || submitting.value || job.value.status === 'running'
  );
  function tone(name) {
    const v = job.value.services?.[name];
    return v === undefined ? 'unknown' : v ? 'online' : 'offline';
  }
  function hint(name) {
    return { unknown: '未检查', online: '运行中', offline: '已停止' }[tone(name)];
  }
  function ask(action) {
    pending.value = action;
    digest.value = release.value.digest;
    dialog.value.showModal();
  }
  async function submit(action) {
    if (busy.value) return;
    warning.value = '';
    submitting.value = true;
    const confirmed = dialog.value.open;
    dialog.value.close();
    try {
      const result = await post(path, {
        action,
        confirm: action,
        digest: (confirmed ? digest.value : release.value.digest) || '',
      });
      data.value.job = {
        id: result.id,
        action,
        status: 'running',
        started: Date.now() / 1000,
        steps: [],
      };
      await refresh();
    } catch (e) {
      warning.value = e.message;
    } finally {
      submitting.value = false;
    }
  }
</script>
<style scoped>
  .ros {
    display: grid;
    gap: 18px;
    min-width: 0;
  }
  .heading,
  .actions,
  .chips {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 10px;
  }
  .heading {
    justify-content: space-between;
  }
  h2 {
    font-size: 18px;
    margin: 0;
  }
  p,
  li {
    line-height: 1.65;
  }
  .group {
    display: grid;
    gap: 8px;
    padding: 10px 0;
    border-bottom: 1px solid var(--border);
  }
  .chips span,
  code {
    font-size: 12px;
    padding: 5px 8px;
    border-radius: 6px;
    background: var(--background);
    color: var(--muted);
  }
  .chips .online {
    background: #e7f7ee;
    color: var(--success);
  }
  .chips .offline {
    color: var(--danger);
  }
  code {
    display: block;
    overflow-wrap: anywhere;
  }
  dialog {
    max-width: min(420px, 90vw);
    padding: 24px;
    color: var(--ink);
    border: 1px solid var(--border);
    border-radius: 12px;
  }
  dialog::backdrop {
    background: rgb(15 30 56 / 38%);
  }
  dialog .actions {
    justify-content: flex-end;
  }
</style>
