<template>
  <form class="chat-stage-confirmation" :aria-labelledby="titleId" :aria-busy="busy"
    @submit.prevent="submitEdit">
    <div class="review-heading">
      <span class="review-icon" aria-hidden="true">
        <Pencil v-if="editing" :size="18" />
        <MessageCircleQuestion v-else :size="19" />
      </span>
      <div>
        <h4 :id="titleId">{{ editing ? '修改需求' : prompt[0] }}</h4>
        <p>{{ editing ? '提交后，我会按新需求重新开始。' : prompt[1] }}</p>
      </div>
    </div>
    <div v-if="editing" class="chat-stage-correction">
      <textarea ref="editor" v-model="draft" rows="4" maxlength="200000" aria-label="修改需求"
        :disabled="busy" placeholder="请填写完整的需求"
        @keydown.enter.exact="submitEdit" @keydown.esc.stop="cancelEdit" />
      <div class="review-edit-actions">
        <span class="review-hint">Enter 提交，Shift + Enter 换行</span>
        <button type="button" :disabled="busy" @click="cancelEdit">取消</button>
        <button type="submit" class="primary chat-stage-correction-submit" :disabled="busy || !changed">
          <LoaderCircle v-if="busy" class="spinner" :size="16" aria-hidden="true" />
          {{ busy ? '正在提交' : '提交修改' }}
        </button>
      </div>
    </div>
    <div v-else class="chat-stage-choices">
      <button type="button" class="stop" :disabled="busy" @click="decide('STOP')">
        <LoaderCircle v-if="busy && pending === 'STOP'" class="spinner" :size="16" aria-hidden="true" />
        <Square v-else :size="13" aria-hidden="true" />
        {{ busy && pending === 'STOP' ? '正在停止' : '停止任务' }}
      </button>
      <button ref="editButton" type="button" :disabled="busy" @click="edit">
        <Pencil :size="15" aria-hidden="true" />修改需求
      </button>
      <button ref="confirmButton" type="button" class="primary" :disabled="busy" @click="decide('CONTINUE')">
        <LoaderCircle v-if="busy && pending === 'CONTINUE'" class="spinner" :size="16" aria-hidden="true" />
        {{ busy && pending === 'CONTINUE' ? '正在确认' : stage === 'DELIVER' ? '确认交付' : '确认继续' }}
        <Check v-if="!busy && stage === 'DELIVER'" :size="16" aria-hidden="true" />
        <ArrowRight v-else-if="!busy" :size="16" aria-hidden="true" />
      </button>
    </div>
    <p v-if="error" role="alert">操作未完成，请重试。若任务状态已改变，请刷新会话。</p>
  </form>
</template>

<script src="../js/components/StageReviewCard.js"></script>
<style scoped src="../styles/components/stage-review-card.css"></style>
