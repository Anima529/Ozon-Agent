<script setup>
import { computed, onMounted, ref } from 'vue'
import ImageFactBrowser from './ImageFactBrowser.vue'
import { requestProductAnalysis, streamProductAnalysis } from '../api/analysis.js'

const props = defineProps({
  importId: {
    type: String,
    required: true,
  },
  skuId: {
    type: String,
    required: true,
  },
  automatic: Boolean,
})
const emit = defineEmits(['ready', 'busy'])
const result = ref(null)
const pending = ref(null)
let activeAnalysis
const error = ref('')
const receivedProgress = ref(false)
const legacySharedImageReason = '共用图片观察，尚未归属当前规格。'
const statusLabels = {
  CONFIRMED: '已确认',
  OBSERVED: '模型识别',
  MISSING: '缺少依据',
  CONFLICTING: '存在冲突',
}
const groupedFacts = computed(groupFactsByImage)
const preferredView = ref('images')
const showingImages = computed(shouldShowImages)

/** 视觉批次到达后可立即浏览图片，纯文字报告仍直接显示文字事实。 */
function shouldShowImages() {
  const { imageGroups, textFacts } = groupedFacts.value
  return imageGroups.length > 0 && (preferredView.value === 'images' || textFacts.length === 0)
}

/**
 * 按图片素材 ID 归组，共用原图入口、缓存标记和规格归属提示。
 *
 * @returns {{textFacts: object[], imageGroups: object[]}} 用于渲染的文字事实和图片分组
 */
function groupFactsByImage() {
  const report = result.value?.report
  const reusedIds = Array.isArray(report?.reusedVisionAssetIds)
    ? new Set(report.reusedVisionAssetIds)
    : null
  const textFacts = []
  const groups = new Map()

  for (const fact of report?.facts ?? []) {
    const evidenceByImage = new Map()
    for (const evidence of fact.evidence) {
      if (evidence.position) {
        const positions = evidenceByImage.get(evidence.reference) ?? []
        positions.push(evidence)
        evidenceByImage.set(evidence.reference, positions)
      }
    }
    if (evidenceByImage.size === 0) {
      textFacts.push(fact)
      continue
    }

    for (const [reference, evidence] of evidenceByImage) {
      if (!groups.has(reference)) {
        groups.set(reference, {
          reference,
          title: imageTitle(reference),
          url: evidenceLink(reference),
          reused: reusedIds?.has(reference) ?? null,
          referenceOnlyCount: 0,
          observations: [],
        })
      }
      const group = groups.get(reference)
      const referenceOnly = fact.status === 'OBSERVED' && fact.skuId !== props.skuId
      if (referenceOnly) {
        group.referenceOnlyCount += 1
      }
      const reason = referenceOnly && fact.reason?.trim() === legacySharedImageReason ? null : fact.reason
      group.observations.push({ fact, evidence, referenceOnly, reason })
    }
  }

  return {
    textFacts,
    imageGroups: [...groups.values()],
  }
}

/**
 * 把素材 ID 转成工作台上的图片名称，保留采集列表中的编号。
 *
 * @param {string} reference 图片素材 ID
 * @returns {string} 规格原图名称、商品图或详情图编号
 */
function imageTitle(reference) {
  if (reference === 'sku') {
    return '规格原图'
  }
  const match = /^(detailImages|images)-(\d+)$/.exec(reference)
  if (!match) {
    return reference
  }
  const category = match[1] === 'detailImages' ? '详情图' : '商品图'
  return `${category} ${Number(match[2]) + 1}`
}

/**
 * 使用固定规格读取或生成事实清单。失败时保留之前的可用结果。
 *
 * @param {'read'|'text'|'vision'} mode 要执行的操作
 * @param {AbortSignal} [signal] 本次自动流程的取消信号
 * @returns {Promise<boolean>} 已取得有事实的最终报告时为真
 */
function runAnalysis(mode, signal) {
  if (pending.value) {
    return activeAnalysis
  }
  pending.value = mode
  emit('busy', mode !== 'read')
  activeAnalysis = loadAnalysis(mode, signal)
  return activeAnalysis
}

/**
 * 逐批展示视觉结果，只有后端确认保存最终报告后才解锁规划。
 * @param {'read'|'text'|'vision'} mode 读取、提取文字或分析图片
 * @param {AbortSignal} [signal] 自动流程的取消信号
 * @returns {Promise<boolean>} 完整报告包含事实时为真
 */
async function loadAnalysis(mode, signal) {
  error.value = ''
  receivedProgress.value = false
  try {
    if (mode === 'vision') {
      result.value = await streamProductAnalysis(props.importId, props.skuId, showProgress, signal)
    } else {
      result.value = await requestProductAnalysis(props.importId, props.skuId, mode)
    }
    // 流式进度只供预览，规划使用成功保存的最终报告。
    const ready = Boolean(result.value?.report?.facts?.length)
    emit('ready', ready)
    if (!ready && mode === 'vision') {
      error.value = '多模态分析未返回可用于规划的商品事实。'
    }
    return ready
  } catch (failure) {
    error.value = failure.message
    return false
  } finally {
    pending.value = null
    emit('busy', false)
  }
}

/**
 * 等待正在读回的历史报告，随后执行多模态分析；同一张工作台中在途的视觉分析可直接复用。
 * @param {AbortSignal} signal 本次自动流程的取消信号
 * @returns {Promise<boolean>} 收到本轮视觉分析的最终报告时为真
 */
async function prepareForPlan(signal) {
  if (pending.value === 'vision') {
    return activeAnalysis
  }
  await activeAnalysis
  return !signal.aborted && runAnalysis('vision', signal)
}

/**
 * 将模型刚完成的批次并入显示，分析失败后仍保留已到达的观察。
 *
 * @param {object} progress 当前报告快照及素材访问路径
 */
function showProgress(progress) {
  result.value = progress
  receivedProgress.value = true
}

/** 页面首次显示时恢复当前规格已保存的报告。 */
function restoreAnalysis() {
  if (!props.automatic) {
    return runAnalysis('read')
  }
}

/**
 * 生成当前报告对应的本地图像证据链接。
 *
 * @param {string} reference 报告中通过引用校验的素材 ID
 * @returns {string} 本地规格图或候选图的访问地址
 */
function evidenceLink(reference) {
  if (reference === 'sku') {
    return `${result.value.skuPath}/asset`
  }
  return `${result.value.skuPath}/material-bundle/${encodeURIComponent(reference)}`
}

defineExpose({ prepareForPlan })
onMounted(restoreAnalysis)
</script>

<template>
  <section class="analysis work-panel">
    <h3>商品事实</h3>
    <p>多模态分析会复用已读过的图片，只分批发送新图片。</p>
    <div class="actions">
      <button type="button" :disabled="automatic || Boolean(pending)" @click="runAnalysis('text')">
        提取文字事实
      </button>
      <button type="button" :disabled="automatic || Boolean(pending)" @click="runAnalysis('vision')">
        多模态分析
      </button>
    </div>
    <div v-if="pending === 'vision' && receivedProgress">
      <p role="status">
        已完成 {{ result.report.analyzedAssetIds.length }} / {{ result.report.totalVisionImageCount }} 张。
      </p>
      <progress
        aria-label="已完成图片"
        :value="result.report.analyzedAssetIds.length"
        :max="result.report.totalVisionImageCount"
      />
    </div>
    <p v-else-if="pending" role="status">
      {{ pending === 'vision' ? '正在分批分析图文，素材较多时可能需要几分钟…' : '正在读取商品事实…' }}
    </p>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="result">
      <p v-if="result.report.reasoningModel">
        {{ result.report.reasoningModel }}
        <span v-if="pending !== 'vision' || !receivedProgress">
          · 已分析 {{ result.report.analyzedAssetIds.length }} 张图。
        </span>
        <span v-if="Array.isArray(result.report.reusedVisionAssetIds)">
          本轮已完成 {{ result.report.visionBatchCount }} 个模型请求，复用 {{ result.report.reusedVisionAssetIds.length }} 张图。
        </span>
        <span v-else-if="result.report.visionBatchCount">
          共 {{ result.report.visionBatchCount }} 批，其中 {{ result.report.reusedVisionBatchCount }} 批复用本地结果。
        </span>
        <span v-if="result.report.omittedImageCount">
          另有 {{ result.report.omittedImageCount }} 张未发送。
        </span>
      </p>
      <p v-else>来源为插件导出的文字。</p>
      <div v-if="groupedFacts.textFacts.length && groupedFacts.imageGroups.length" class="fact-views"
        role="group" aria-label="选择事实来源">
        <button type="button" :aria-pressed="showingImages" @click="preferredView = 'images'">
          图片观察 · {{ groupedFacts.imageGroups.length }} 张
        </button>
        <button type="button" :aria-pressed="!showingImages" @click="preferredView = 'text'">
          文字事实 · {{ groupedFacts.textFacts.length }} 条
        </button>
      </div>
      <ImageFactBrowser v-if="groupedFacts.imageGroups.length" v-show="showingImages"
        :groups="groupedFacts.imageGroups" :status-labels="statusLabels" />
      <dl v-if="!showingImages && groupedFacts.textFacts.length" class="facts">
        <div v-for="fact in groupedFacts.textFacts" :key="fact.id" class="fact">
          <dt>
            {{ fact.attribute }}
            <span class="fact-status" :data-status="fact.status">{{ statusLabels[fact.status] }}</span>
          </dt>
          <dd>
            <p v-if="fact.value">{{ fact.value }} {{ fact.unit }}</p>
            <p v-if="fact.reason">{{ fact.reason }}</p>
            <ul v-if="fact.evidence.length">
              <li v-for="(evidence, index) in fact.evidence" :key="index">
                <code>{{ evidence.reference }}</code>
                <span> · {{ evidence.excerpt }}</span>
              </li>
            </ul>
          </dd>
        </div>
      </dl>
    </template>
  </section>
</template>

<style scoped>
.analysis {
  margin-top: 1.75rem;
}

.actions {
  display: flex;
  flex-wrap: wrap;
  gap: 0.75rem;
}

.fact {
  padding: 0.75rem 0;
  border-top: 1px solid #d1dbdc;
}

.fact-views {
  display: inline-flex;
  flex-wrap: wrap;
  gap: 4px;
  margin-block: 6px;
  padding: 4px;
  border-radius: 8px;
  background: #edf0e7;
}

.fact-views button {
  border-color: transparent;
  background: transparent;
}

.fact-views button[aria-pressed="true"] {
  border-color: var(--line);
  background: var(--surface);
}

@media (max-width: 450px) {
  .fact-views button {
    font-size: 13px;
    padding-inline: 8px;
  }
}

dt {
  font-weight: 600;
}

dd {
  margin-inline-start: 0;
}

dd p {
  margin: 0.45rem 0;
}

ul {
  overflow-wrap: anywhere;
  padding-inline-start: 1.25rem;
}

</style>
