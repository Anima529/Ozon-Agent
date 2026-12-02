<script setup>
import { computed, onMounted, ref } from 'vue'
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
})
const result = ref(null)
const pending = ref(null)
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
 */
async function runAnalysis(mode) {
  if (pending.value) {
    return
  }

  pending.value = mode
  error.value = ''
  receivedProgress.value = false
  try {
    if (mode === 'vision') {
      result.value = await streamProductAnalysis(props.importId, props.skuId, showProgress)
    } else {
      result.value = await requestProductAnalysis(props.importId, props.skuId, mode)
    }
  } catch (failure) {
    error.value = failure.message
  } finally {
    pending.value = null
  }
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
  return runAnalysis('read')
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

onMounted(restoreAnalysis)
</script>

<template>
  <section class="analysis">
    <h3>商品事实</h3>
    <p>多模态分析会复用已读过的图片，只分批发送新图片。</p>
    <div class="actions">
      <button type="button" :disabled="Boolean(pending)" @click="runAnalysis('text')">
        提取文字事实
      </button>
      <button type="button" :disabled="Boolean(pending)" @click="runAnalysis('vision')">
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
      <dl v-if="groupedFacts.textFacts.length" class="facts">
        <div v-for="fact in groupedFacts.textFacts" :key="fact.id" class="fact">
          <dt>
            {{ fact.attribute }} · {{ statusLabels[fact.status] }}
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
      <section v-for="group in groupedFacts.imageGroups" :key="group.reference" class="image-group">
        <header class="image-header">
          <h4>
            <a :href="group.url" target="_blank" rel="noreferrer" class="image-link">
              <img :src="group.url" alt="" width="64" height="64" loading="lazy" decoding="async" />
              {{ group.title }}
            </a>
          </h4>
          <span class="observation-count">{{ group.observations.length }} 条观察</span>
          <span v-if="group.reused === true" class="origin reused">复用结果</span>
          <span v-else-if="group.reused === false" class="origin fresh">本轮识别</span>
          <span
            v-if="group.referenceOnlyCount > 0"
            class="observation-count"
            title="这些观察描述图中的对象，尚无依据把它们用于当前规格的套图。"
          >
            {{ group.referenceOnlyCount === group.observations.length ? '仅供参考' : '部分观察仅供参考' }}
          </span>
        </header>
        <dl class="image-observations">
          <div v-for="{ fact, evidence, referenceOnly, reason } in group.observations" :key="fact.id" class="fact image-observation">
            <dt>
              {{ fact.attribute }} · {{ statusLabels[fact.status] }}
              <span v-if="referenceOnly && group.referenceOnlyCount !== group.observations.length"> · 仅供参考</span>
            </dt>
            <dd>
              <p v-if="fact.value">{{ fact.value }} {{ fact.unit }}</p>
              <p v-if="reason">{{ reason }}</p>
              <ul>
                <li v-for="(source, index) in evidence" :key="index">
                  {{ source.position }} · {{ source.excerpt }}
                </li>
              </ul>
            </dd>
          </div>
        </dl>
      </section>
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

.image-group {
  border: 1px solid #d1dbdc;
  border-radius: 0.5rem;
  margin-top: 1rem;
  padding: 0.75rem 1rem;
}

.image-header,
.image-link {
  display: flex;
  align-items: center;
  gap: 0.75rem;
}

.image-header {
  flex-wrap: wrap;
}

.image-header h4 {
  margin: 0;
}

.image-link img {
  flex-shrink: 0;
  object-fit: contain;
  border: 1px solid #d1dbdc;
  border-radius: 0.25rem;
}

.observation-count {
  color: #495d75;
  font-size: 0.875rem;
}

.image-observations {
  margin: 0.75rem 0 0;
}

.image-observation ul {
  margin: 0.45rem 0 0;
}

.image-observation:last-child {
  padding-bottom: 0;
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

.origin {
  display: inline-block;
  padding: 0.12rem 0.45rem;
  border-radius: 0.25rem;
  font-size: 0.8rem;
  white-space: nowrap;
}

.reused {
  background: #e3f2e9;
  color: #1e593b;
}

.fresh {
  background: #e7eefb;
  color: #284e86;
}
</style>
