<script setup>
import { ref } from 'vue'
import { saveReviewIssue } from '../api/generation.js'

const props = defineProps({
  skuPath: { type: String, required: true },
  imageId: { type: String, required: true },
  version: { type: String, required: true },
  revision: { type: String, required: true },
  report: { type: Object, default: null },
  busy: { type: Boolean, default: false },
  error: { type: String, default: '' },
  previous: { type: Boolean, default: false },
  canRetry: { type: Boolean, default: false },
})

const emit = defineEmits(['retry', 'saved', 'refresh'])
const draft = ref(null)
const saving = ref(false)
const editError = ref('')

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

/**
 * 比较当前意见与该问题的模型原文，决定是否提供恢复入口。
 * @param {number} index 报告中的问题序号
 * @returns {boolean} 用户曾修改这条意见或建议时为真
 */
function hasChanges(index) {
  const original = props.report?.modelIssues?.[index]
  const current = props.report?.issues[index]
  return Boolean(original && (current.detail !== original.detail || current.correction !== original.correction))
}

/**
 * 保存打开编辑器时看到的文本，用来检测其他页面的并发修改。
 * @param {number} index 要编辑的问题
 */
function editIssue(index) {
  const issue = props.report.issues[index]
  editError.value = ''
  draft.value = {
    index,
    checkedAt: props.report.checkedAt,
    previousDetail: issue.detail,
    previousCorrection: issue.correction,
    detail: issue.detail,
    correction: issue.correction,
  }
}

/** 放弃本次输入，重新显示已保存的意见。 */
function cancelEdit() {
  draft.value = null
  editError.value = ''
}

/**
 * 保存正在编辑的文字。失败时保留输入，并重新读取服务端最新意见供再次核对。
 */
async function submitEdit() {
  if (saving.value || !draft.value) {
    return
  }
  const { index, ...edit } = draft.value
  saving.value = true
  editError.value = ''
  try {
    const report = await saveReviewIssue(props.skuPath, props.imageId, props.version, props.revision, index, edit)
    emit('saved', report)
    cancelEdit()
  } catch (failure) {
    editError.value = failure.message
    emit('refresh')
  } finally {
    saving.value = false
  }
}

/**
 * 将单条意见和建议恢复为模型原文，保留其他问题的手动修改。
 * @param {number} index 需要恢复的问题序号
 */
function restoreIssue(index) {
  editIssue(index)
  const original = props.report.modelIssues[index]
  draft.value.detail = original.detail
  draft.value.correction = original.correction
  return submitEdit()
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
        <small v-if="hasChanges(index)"> · 已手动修改</small>
        <form v-if="draft?.index === index" class="review-edit" @submit.prevent="submitEdit">
          <label>质检意见
            <textarea v-model="draft.detail" maxlength="500" rows="3" required :disabled="saving"></textarea>
          </label>
          <label>修正建议
            <textarea v-model="draft.correction" maxlength="500" rows="3" required :disabled="saving"></textarea>
          </label>
          <div class="review-actions">
            <button type="submit" :disabled="saving || !draft.detail.trim() || !draft.correction.trim()">
              {{ saving ? '保存中…' : '保存修改' }}
            </button>
            <button type="button" :disabled="saving" @click="cancelEdit">取消</button>
          </div>
          <p v-if="editError" role="alert">{{ editError }}</p>
        </form>
        <template v-else>
          <p>{{ issue.detail }}</p>
          <p>修正建议 · {{ issue.correction }}</p>
          <div v-if="!previous && !busy" class="review-actions">
            <button type="button" :disabled="!!draft" @click="editIssue(index)">编辑意见</button>
            <button v-if="hasChanges(index)" type="button" :disabled="!!draft" @click="restoreIssue(index)">
              恢复模型原文
            </button>
          </div>
        </template>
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

.review-edit label {
  display: grid;
  gap: 0.25rem;
  margin-block: 0.5rem;
}

.review-edit textarea {
  box-sizing: border-box;
  width: 100%;
  padding: 0.5rem;
  font: inherit;
  resize: vertical;
}

.review-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 0.5rem;
  margin-block: 0.5rem;
}
</style>
