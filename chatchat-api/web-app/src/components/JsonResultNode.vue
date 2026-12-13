<template>
  <span v-if="!node.entries" class="json-value">{{ node.text }}</span>
  <details v-else :open="open" @toggle="open = $event.currentTarget.open">
    <summary>{{ node.entries.length }} {{ node.array ? '项' : '个字段' }}</summary>
    <template v-if="open">
      <dl>
        <div v-for="[key, child] in node.entries.slice(0, limit)" :key="key" class="json-entry">
          <dt>{{ key }}</dt>
          <dd><JsonResultNode :node="child" /></dd>
        </div>
      </dl>
      <button v-if="node.entries.length > limit" type="button" @click="limit += 50">显示更多</button>
    </template>
  </details>
</template>

<script src="../js/components/JsonResultNode.js"></script>
<style scoped src="../styles/components/json-result-node.css"></style>
