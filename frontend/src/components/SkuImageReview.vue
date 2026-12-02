<script setup>
defineProps({
  report: { type: Object, default: null },
  busy: { type: Boolean, default: false },
  error: { type: String, default: '' },
  previous: { type: Boolean, default: false },
  canRetry: { type: Boolean, default: false },
})

defineEmits(['retry'])

const labels = {
  CHECKING: '质检中',
  PASSED: '通过',
  NEEDS_CHANGES: '待修正',
  MANUAL_REVIEW: '需人工复核',
  FAILED: '质检失败',
}

const categoryLabels = {
  PRODUCT: '商品一致性',
  COPY: '俄语文案',
  FACT: '尺寸与事实',
  VISUAL: '视觉表达',
}
</script>

<template>
  <section class="image-review" :data-result="report?.status" aria-label="成图质检">
    <p role="status">
      <strong>{{ previous ? '上一版质检' : '成图质检' }}</strong>
      · {{ busy ? '质检中' : labels[report?.status] ?? (error ? '质检失败' : '待质检') }}
    </p>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-else-if="report?.message">{{ report.message }}</p>
    <ul v-if="report?.issues?.length" class="review-issues">
      <li v-for="(issue, index) in report.issues" :key="index">
        <strong>{{ categoryLabels[issue.category] }} · {{ issue.location }}</strong>
        <p>{{ issue.detail }}</p>
        <p>修正建议 · {{ issue.correction }}</p>
      </li>
    </ul>
    <button
      v-if="canRetry && (error || report?.status === 'FAILED')"
      type="button"
      :disabled="busy"
      @click="$emit('retry')"
    >
      重新质检
    </button>
  </section>
</template>

<style scoped>
.image-review {
  margin-block: 0.75rem;
  padding: 0.65rem 0.8rem;
  border-inline-start: 3px solid #a4bcba;
  background: #f3f6f6;
  overflow-wrap: anywhere;
}

.image-review p {
  margin-block: 0.2rem;
}

.review-issues {
  margin: 0.55rem 0;
  padding-inline-start: 1.4rem;
}

.review-issues li + li {
  margin-block-start: 0.65rem;
}
</style>
