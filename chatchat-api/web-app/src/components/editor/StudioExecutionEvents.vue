<template>
  <details v-if="rows.length" class="studio-events">
    <summary><span aria-live="polite">{{ rows[0].label }}</span> · {{ rows[0].time }}</summary>
    <ol aria-label="执行事件，最新在前">
      <li v-for="row in rows" :key="row.id"><time>{{ row.time }}</time>{{ row.label }}</li>
    </ol>
  </details>
</template>
<script src="../../js/components/editor/StudioExecutionEvents.js"></script>
<style scoped src="../../styles/components/editor/studio-execution-events.css"></style>
