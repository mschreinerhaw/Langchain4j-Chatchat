<template>
  <details v-if="rows.length" class="studio-events">
    <summary><span aria-live="polite">{{ rows[0].label }}</span> · {{ rows[0].time }}</summary>
    <ol aria-label="执行事件，最新在前">
      <li v-for="row in rows" :key="row.id"><time>{{ row.time }}</time>{{ row.label }}</li>
    </ol>
  </details>
</template>

<script setup>
import { computed } from 'vue';

const props = defineProps({ events: Array });
const titles = {
  TASK_CREATED:'任务已提交', TASK_STARTED:'任务已启动', CODE_COMMITTED:'已保存代码',
  EXECUTION_STARTED:'开始执行', EXECUTION_FINISHED:'执行结束', VALIDATION_RECORDED:'验证完成',
  CANCELLATION_REQUESTED:'正在停止', TASK_FINISHED:'任务结束',
  'session.created':'会话已建立', 'worker.ready':'执行环境已就绪', 'task.accepted':'已接收任务',
  'model.request.started':'正在请求模型', 'model.request.completed':'模型已响应',
  'model.request.failed':'模型请求失败', 'studio.draft.updated':'代码草稿已更新',
  'tool.started':'调用工具', 'tool.completed':'工具已返回', 'tool.failed':'工具调用失败',
  'turn.completed':'本轮分析完成', 'delivery.prepared':'成果已准备', 'delivery.sealed':'成果已确认',
  's3.delivery.uploaded':'成果已上传', 'delivery.content.reviewed':'已检查交付内容'
};
const phases = { ALLOCATION_STARTED:'正在准备环境', CONTAINER_ALLOCATED:'已分配环境',
  WORKSPACE_READY:'工作区已就绪', WORKER_STOP_CONFIRMED:'执行环境已停止' };
const tools = { read:'读取文件', write:'写入文件', edit:'编辑文件', bash:'执行命令',
  workspace_metadata:'查询数据库元数据', glob:'查找文件', grep:'搜索内容' };

const rows = computed(() => {
  const result = [];
  for (const event of props.events || []) {
    let data = event?.payload;
    if (typeof data === 'string') {
      try { data = JSON.parse(data); } catch { data = null; }
    }
    const type = data?.nativeEventType || event?.type;
    let label = type === 'runtime.phase' ? phases[data.phase] : titles[type];
    if (typeof label !== 'string') continue;
    if (type === 'TASK_FINISHED') label = ({COMPLETED:'任务已完成',FAILED:'任务失败',CANCELLED:'任务已停止'})[event.status] || label;
    if (type.startsWith('tool.')) {
      const name = String(data?.summary || event.summary || '').replace(/^runtime_resources_/, '');
      if (/^[a-z][a-z0-9_.-]{0,50}$/i.test(name) && !/opencode/i.test(name)) label += ' · ' + (tools[name] || name);
    }
    const date = new Date(data?.nativeOccurredAt || event.occurredAt || event.createTime);
    const time = Number.isNaN(date.getTime()) ? '#' + event.sequence : date.toLocaleTimeString('zh-CN',{hour12:false});
    result.push({ id:event.eventId || event.sequence, label, time });
  }
  return result.reverse();
});
</script>

<style scoped>
.studio-events { margin:6px 0; width:100%; min-width:0; color:#64748b; font-size:12px; line-height:1.8; overflow-wrap:anywhere; }
.studio-events summary { cursor:pointer; }
.studio-events ol { list-style:none; margin:4px 0; padding:0; max-height:144px; overflow:auto; }
.studio-events time { font-variant-numeric:tabular-nums; margin-right:8px; }
</style>
