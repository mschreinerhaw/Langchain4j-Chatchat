<template>
  <ul v-if="cards.length" class="chat-attachments" aria-label="附件">
    <li v-for="card in cards" :key="card.key" class="chat-attachment-card">
      <component :is="card.canPreview ? 'button' : 'div'" :type="card.canPreview ? 'button' : undefined"
        class="chat-attachment-main" :aria-label="card.canPreview ? '预览 ' + card.name : undefined"
        @click="card.canPreview && open(card)">
        <span class="chat-attachment-icon" :data-type="card.extension" aria-hidden="true">
          <component :is="card.icon" :size="20" />
        </span>
        <span class="chat-attachment-info">
          <strong :title="card.name">{{ card.name }}</strong>
          <span>{{ card.file.state === 'uploading' ? '上传中' : card.file.state === 'failed' ? '上传失败'
            : [card.extension.toUpperCase(), sizeLabel(card.size)].filter(Boolean).join(' · ') }}</span>
        </span>
      </component>
      <button v-if="editable && card.file.state === 'failed'" type="button" class="chat-attachment-action"
        :disabled="disabled" @click="$emit('retry-file', card.key)">重试</button>
      <button v-if="editable" type="button" class="chat-attachment-action"
        :disabled="disabled" aria-label="移除附件" @click="$emit('remove-file', card.key)"><X :size="16" /></button>
      <small v-if="card.file.error" class="chat-attachment-error" role="alert">{{ card.file.error }}</small>
    </li>
  </ul>
  <Teleport v-if="selected" to="body">
    <dialog ref="dialog" class="chat-attachment-dialog" :aria-label="'预览 ' + selected.name"
      @cancel.prevent="close" @click.self="close">
      <header>
        <strong :title="selected.name">{{ selected.name }}</strong>
        <button type="button" aria-label="关闭预览" @click="close"><X :size="20" /></button>
      </header>
      <div class="chat-attachment-preview">
        <p v-if="loading" role="status"><LoaderCircle :size="16" /> 正在读取预览…</p>
        <p v-else-if="error" role="status">{{ error }}</p>
        <img v-else-if="preview?.url" :src="preview.url" :alt="selected.name" />
        <ExplorationDataTable v-else-if="preview?.table?.rows.length" :table="preview.table" :paginate="false" />
        <pre v-else-if="preview?.text">{{ preview.text }}</pre>
        <p v-else>暂无可预览的内容。</p>
      </div>
    </dialog>
  </Teleport>
</template>

<script src="../js/components/ChatAttachmentCards.js"></script>
<style scoped src="../styles/components/chat-attachment-cards.css"></style>
