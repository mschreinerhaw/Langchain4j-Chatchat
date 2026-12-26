<template>
  <span v-if="!node.entries" class="json-value"><ReportValue :value="node.text" /></span>
  <component v-else :is="expanded ? 'div' : 'details'" :open="expanded ? undefined : open"
    @toggle="open = $event.currentTarget.open">
    <summary v-if="!expanded">展开内容</summary>
    <template v-if="expanded || open">
      <dl>
        <div v-for="[key, child] in node.entries.slice(0, limit)" :key="key" class="json-entry">
          <dt>{{ key }}</dt>
          <dd><JsonResultNode :node="child" /></dd>
        </div>
      </dl>
      <button v-if="node.entries.length > limit" type="button" @click="limit += 50">显示更多</button>
    </template>
  </component>
</template>

<script src="../js/components/JsonResultNode.js"></script>
<style scoped src="../styles/components/json-result-node.css"></style>
