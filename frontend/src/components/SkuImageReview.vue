<script setup>
import { computed, ref } from 'vue'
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

/** 将有效意见与模型原文按稳定编号关联，删除其他意见后仍可定位到同一条。 */
function reviewEntries() {
  const report = props.report
  const originals = report?.modelIssues ?? report?.issues ?? []
  const entries = (report?.issues ?? []).map((issue, index) => {
    const id = report.issueIds?.[index] ?? 'model-' + index
    const original = id.startsWith('model-') ? originals[Number(id.slice(6))] : null
    return { id, issue, original }
  })
  // 新建意见或其他页面刚删除了正在编辑的行时，保留本页草稿。
  if (draft.value && !entries.some(entry => entry.id === draft.value.id)) {
    entries.push({ id: draft.value.id, issue: draft.value.issue, original: null })
  }
  return entries
}

/** 列出已被人工删除的模型原文，供逐条恢复。 */
function removedModelIssues() {
  const report = props.report
  if (!report?.modelIssues) {
    return []
  }
  const activeIds = new Set(report.issueIds)
  return report.modelIssues.map((issue, index) => ({ id: 'model-' + index, issue }))
    .filter(entry => !activeIds.has(entry.id))
}

/** 检查已有模型结论且这份报告属于当前成图时，允许人工处理意见。 */
function canEditReport() {
  return !props.previous && !props.busy
    && ['PASSED', 'NEEDS_CHANGES', 'MANUAL_REVIEW'].includes(props.report?.status)
}

const entries = computed(reviewEntries)
const removed = computed(removedModelIssues)
const editable = computed(canEditReport)

/**
 * 打开新问题或现有意见的独立草稿，同时记下旧值以检测并发修改。
 * @param {object} [entry] 当前意见，省略时补录人工发现的问题
 */
function editIssue(entry) {
  editError.value = ''
  const previous = entry?.issue ?? null
  draft.value = {
    id: entry?.id ?? 'manual-' + crypto.randomUUID(),
    checkedAt: props.report.checkedAt,
    previous,
    issue: previous ? { ...previous } : { category: 'VISUAL', location: '', detail: '', correction: '' },
  }
}

/** 放弃本次输入，重新显示已保存的意见。 */
function cancelEdit() {
  draft.value = null
  editError.value = ''
}

/**
 * 按问题编号保存本次变更，冲突时保留草稿并刷新已保存的内容。
 * @param {string} id 问题编号
 * @param {object|null} previous 开始操作时看到的意见
 * @param {object|null} issue 目标意见，删除时为空
 * @param {number} checkedAt 本次操作依据的模型报告时间
 */
async function persistIssue(id, previous, issue, checkedAt) {
  if (saving.value || !editable.value) {
    return
  }
  saving.value = true
  editError.value = ''
  try {
    const report = await saveReviewIssue(props.skuPath, props.imageId, props.version, props.revision,
      id, { checkedAt, previous, issue })
    emit('saved', report)
    cancelEdit()
  } catch (failure) {
    editError.value = failure.message
    emit('refresh')
  } finally {
    saving.value = false
  }
}

/** 提交编辑器中的类别、位置、意见和修正建议。 */
function submitEdit() {
  const { id, previous, issue, checkedAt } = draft.value
  return persistIssue(id, previous, issue, checkedAt)
}

/**
 * 删除选定问题；确认后只修改这张成图的这一条意见。
 * @param {object} entry 正在查看的问题
 */
function deleteIssue(entry) {
  if (window.confirm('删除这条质检意见？')) {
    return persistIssue(entry.id, entry.issue, null, props.report.checkedAt)
  }
}

/**
 * 比对模型原文和当前意见，用于显示逐条回退入口。
 * @param {object} entry 当前问题及其来源
 * @returns {boolean} 至少一个字段已有人工修改时为真
 */
function hasChanges(entry) {
  return entry.original && ['category', 'location', 'detail', 'correction']
    .some(field => entry.original[field] !== entry.issue[field])
}
</script>

<template>
  <section class="image-review" :data-result="report?.status" aria-label="成图质检">
    <p role="status">
      <strong>{{ previous ? '上一版质检' : '成图质检' }}</strong>
      · {{ busy ? '质检中' : labels[report?.status] ?? (error ? '质检失败' : '待质检') }}
      <small v-if="report?.modelStatus && report.modelStatus !== report.status">
        （模型原结论：{{ labels[report.modelStatus] }}）
      </small>
    </p>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-else-if="report?.message">{{ report.message }}</p>
    <ul v-if="entries.length" class="review-issues">
      <li v-for="entry in entries" :key="entry.id">
        <form v-if="editable && draft?.id === entry.id" class="review-edit" @submit.prevent="submitEdit">
          <label>问题类别
            <select v-model="draft.issue.category" required :disabled="saving">
              <option v-for="(label, value) in categoryLabels" :key="value" :value="value">{{ label }}</option>
            </select>
          </label>
          <label>画面位置
            <input v-model.trim="draft.issue.location" maxlength="500" required :disabled="saving">
          </label>
          <label>质检意见
            <textarea v-model.trim="draft.issue.detail" maxlength="500" rows="3" required :disabled="saving"></textarea>
          </label>
          <label>修正建议
            <textarea v-model.trim="draft.issue.correction" maxlength="500" rows="3" required :disabled="saving"></textarea>
          </label>
          <div class="review-actions">
            <button type="submit" :disabled="saving || !draft.issue.location || !draft.issue.detail || !draft.issue.correction">
              {{ saving ? '保存中…' : '保存修改' }}
            </button>
            <button type="button" :disabled="saving" @click="cancelEdit">取消</button>
          </div>
        </form>
        <template v-else>
          <strong>{{ categoryLabels[entry.issue.category] }} · {{ entry.issue.location }}</strong>
          <small v-if="!entry.original"> · 人工补录</small>
          <small v-else-if="hasChanges(entry)"> · 已手动修改</small>
          <p>{{ entry.issue.detail }}</p>
          <p>修正建议 · {{ entry.issue.correction }}</p>
          <div v-if="editable" class="review-actions">
            <button type="button" :disabled="!!draft || saving" @click="editIssue(entry)">编辑意见</button>
            <button v-if="hasChanges(entry)" type="button" :disabled="!!draft || saving"
              @click="persistIssue(entry.id, entry.issue, entry.original, report.checkedAt)">恢复模型原文</button>
            <button type="button" :disabled="!!draft || saving" @click="deleteIssue(entry)">删除意见</button>
          </div>
        </template>
      </li>
    </ul>
    <button v-if="editable && !draft" type="button" :disabled="saving" @click="editIssue()">
      {{ report.issues.length ? '添加质检意见' : '编辑意见' }}
    </button>
    <details v-if="removed.length">
      <summary>已删除的模型意见（{{ removed.length }}）</summary>
      <ul>
        <li v-for="entry in removed" :key="entry.id">
          <strong>{{ categoryLabels[entry.issue.category] }} · {{ entry.issue.location }}</strong>
          <p>{{ entry.issue.detail }}</p>
          <p>修正建议 · {{ entry.issue.correction }}</p>
          <button v-if="editable" type="button" :disabled="!!draft || saving"
            @click="persistIssue(entry.id, null, entry.issue, report.checkedAt)">恢复这条意见</button>
        </li>
      </ul>
    </details>
    <p v-if="editError" role="alert">{{ editError }}</p>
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

.review-edit :is(input, select, textarea) {
  box-sizing: border-box;
  width: 100%;
  padding: 0.5rem;
  font: inherit;
}

.review-edit textarea {
  resize: vertical;
}

.review-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 0.5rem;
  margin-block: 0.5rem;
}
</style>
