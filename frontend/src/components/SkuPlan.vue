<script setup>
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { requestImagePlan, updateImagePlan } from '../api/planning.js'
import SkuGeneration from './SkuGeneration.vue'
import PlanEditor from './PlanEditor.vue'

const props = defineProps({
  stage: {
    type: String,
    required: true,
  },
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

const result = ref(null)
const emit = defineEmits(['ready', 'reviewed', 'busy', 'outputBusy'])
const pending = ref(null)
let activePlanRequest
const error = ref('')
const generationKey = ref(0)
const outputOpened = ref(false)
const generationPanel = ref(null)
const editingId = ref(null)
const generationBlockReason = computed(generationPlanStatus)
const actionImageId = ref(null)
const originals = computed(indexOriginalImages)
const factsById = computed(indexReferencedFacts)
const sellingPoints = computed(groupSellingPoints)
const imageTypeLabels = new Map(Object.entries({
  MAIN: '主图',
  DETAIL: '细节图',
  SELLING_POINT: '卖点图',
  FUNCTION: '功能图',
  DIMENSION: '尺寸图',
  SCENE: '场景图',
}))

/**
 * 从当前生效的图卡汇总购买理由；同一理由可关联多张图，编辑或恢复后同步更新。
 * @returns {Map<string, Map<string, string>>} 中文卖点及其对应图卡的编号和名称
 */
function groupSellingPoints() {
  const points = new Map()
  for (const [index, image] of (result.value?.plan.images ?? []).entries()) {
    for (const caption of image.copy ?? []) {
      if (!caption.sellingPoint) {
        continue
      }
      if (!points.has(caption.sellingPoint)) {
        points.set(caption.sellingPoint, new Map())
      }
      const type = imageTypeLabels.get(image.type) ?? image.type
      points.get(caption.sellingPoint).set(image.imageId, `第 ${index + 1} 张 · ${type}`)
    }
  }
  return points
}

/**
 * 建立当前计划内引用的事实索引，使用规划时保存的来源快照。
 *
 * @returns {Map<string, object>} 按事实 ID 查找原始证据
 */
function indexReferencedFacts() {
  const facts = new Map()
  for (const fact of result.value?.plan.facts ?? []) {
    facts.set(fact.id, fact)
  }
  return facts
}

/**
 * 按图片编号找到模型原文，用于显示单图修改标记与恢复入口。
 * @returns {Map<string, object>} 本轮模型生成的图卡
 */
function indexOriginalImages() {
  const originals = new Map()
  for (const image of result.value?.modelOriginal?.images ?? []) {
    originals.set(image.imageId, image)
  }
  return originals
}

/**
 * 判断当前图卡是否已有人工修改，历史版本中手动新增的图片也显示修改标记。
 * @param {object} image 已保存的单图计划
 * @returns {boolean} 此图内容有修改时为真
 */
function isModified(image) {
  return Boolean(result.value?.modelOriginal)
    && JSON.stringify(image) !== JSON.stringify(originals.value.get(image.imageId))
}

/** 关闭当前图卡表单并清除已有提示。 */
function finishEditing() {
  editingId.value = null
  actionImageId.value = null
  error.value = ''
}

/**
 * 打开所选卡片的编辑器，其他卡片继续展示已保存的内容。
 * @param {string} imageId 当前图卡编号
 */
function openEditor(imageId) {
  finishEditing()
  editingId.value = imageId
}

/**
 * 读取或生成当前规格计划。生成失败时保留上次成功结果。
 *
 * @param {'read'|'create'} action 本次执行的操作
 * @param {AbortSignal} [signal] 本次自动流程的取消信号
 * @returns {Promise<boolean>} 请求正常完成时为真，读取尚无计划的规格也是正常结果
 */
function loadPlan(action, signal) {
  if (pending.value) {
    return activePlanRequest
  }
  pending.value = action
  emit('busy', action === 'create')
  activePlanRequest = applyPlanResponse(action, signal)
  return activePlanRequest
}

/**
 * 将后端返回的可编辑计划展示在对应规格，生成后缺少结果时保留失败提示。
 * @param {'read'|'create'} action 读取已有计划或创建新计划
 * @param {AbortSignal} [signal] 自动流程的取消信号
 * @returns {Promise<boolean>} 已读回最新状态时为真
 */
async function applyPlanResponse(action, signal) {
  error.value = ''
  try {
    result.value = await requestImagePlan(props.importId, props.skuId, action, signal)
    const ready = Boolean(result.value?.plan?.images?.length)
    emit('ready', ready)
    if (action === 'create' && !ready) {
      error.value = '套图规划结束后未读到已保存的计划。'
      return false
    }
    finishEditing()
    resetOutputPanel()
    return true
  } catch (failure) {
    error.value = failure.message
    return false
  } finally {
    pending.value = null
    emit('busy', false)
  }
}

/**
 * 先找回已保存的计划，包含人工编辑或上次断连后成功落盘的版本；确认缺失后才请求模型。
 * @param {AbortSignal} signal 本次自动流程的取消信号
 * @returns {Promise<boolean>} 已有可供人工编辑的计划时为真
 */
async function prepareForPlan(signal) {
  await activePlanRequest
  if (signal.aborted) {
    return false
  }
  if (result.value?.plan?.images?.length) {
    return true
  }
  if (!await loadPlan('read', signal) || signal.aborted) {
    return false
  }
  return Boolean(result.value?.plan?.images?.length) || loadPlan('create', signal)
}

/**
 * 发布人工编辑或恢复模型原稿。成功后让成图区读取对应版本，失败时保留输入。
 *
 * @param {string} imageId 当前图卡编号
 * @param {object|null} draft 编辑后的单图草稿，恢复原稿时为空
 */
async function publishEdit(imageId, draft) {
  if (pending.value) {
    return
  }
  actionImageId.value = imageId
  pending.value = 'edit'
  error.value = ''
  try {
    result.value = await updateImagePlan(result.value, imageId, draft)
    finishEditing()
    resetOutputPanel()
  } catch (failure) {
    error.value = failure.message
  } finally {
    pending.value = null
  }
}

/** 计划版本变化时丢弃旧成图面板的活动状态，按用户当前所处阶段恢复。 */
function resetOutputPanel() {
  generationKey.value += 1
  outputOpened.value = props.stage === 'output'
  emit('outputBusy', false)
}

/**
 * 人工首次进入成图阶段后才挂载生成面板，之后回看规划仍允许在途任务更新。
 * @param {string} stage 当前显示的工作台阶段
 */
function openOutputPanel(stage) {
  if (stage === 'output') {
    outputOpened.value = true
  }
}

watch(() => props.stage, openOutputPanel, { immediate: true })

/**
 * 提示用户先处理草稿或等待规划请求结束，确保生图采用刚刚看到的有效计划。
 * @returns {string} 阻止生成的原因，空字符串表示可开始
 */
function generationPlanStatus() {
  if (pending.value) {
    return '等待套图规划就绪'
  }
  if (editingId.value) {
    return '请先保存或取消本图修改'
  }
  return ''
}

/** 用户点击规划页的下一步后，等待当前计划的成图面板挂载，再启动整套生成。 */
async function generatePlannedSet() {
  await nextTick()
  if (props.stage === 'output' && !generationBlockReason.value) {
    await generationPanel.value?.startImageSet()
  }
}

/** 页面进入选定规格时恢复已保存计划。 */
function restorePlan() {
  if (!props.automatic) {
    return loadPlan('read')
  }
}

/**
 * 生成当前素材包的图片证据地址。
 *
 * @param {string} materialId 计划或证据引用的图片 ID
 * @returns {string} 对应的本地图片接口
 */
function materialUrl(materialId) {
  if (materialId === 'sku') {
    return `${result.value.skuPath}/asset`
  }
  return `${result.value.skuPath}/material-bundle/${encodeURIComponent(materialId)}`
}

/**
 * 将一张组合图兼顾的表达目标显示为工作台图型名称。
 *
 * @param {string[]} goals 后端返回的兼顾目标
 * @returns {string} 可直接显示的图型名称列表
 */
function coverageLabels(goals) {
  const labels = []
  for (const type of goals) {
    labels.push(imageTypeLabels.get(type) ?? type)
  }
  return labels.join('、')
}

defineExpose({ prepareForPlan, generationBlockReason, generatePlannedSet })
onMounted(restorePlan)
</script>

<template>
  <section v-show="stage === 'plan'" class="planning work-panel">
    <h3>套图规划</h3>
    <p>准备 SKU 素材包并提取商品事实后，即可规划每张图的俄语文案和素材。</p>
    <button type="button" :disabled="automatic || Boolean(pending || editingId)" @click="loadPlan('create')">
      {{ result ? '重新生成套图计划' : '生成套图计划' }}
    </button>
    <p v-if="pending && !actionImageId" role="status">
      <template v-if="pending === 'create'">正在生成套图计划…</template>
      <template v-else>正在读取套图计划…</template>
    </p>
    <p v-if="error && !actionImageId" role="alert">
      {{ error }}
      <button type="button" :disabled="automatic || Boolean(pending)" @click="loadPlan('read')">重新载入已保存计划</button>
    </p>
    <template v-if="result">
      <p>{{ result.plan.reasoningModel }} · 已规划 {{ result.plan.images.length }} 张</p>
      <section class="selling-points">
        <h4>商品卖点</h4>
        <ul v-if="sellingPoints.size">
          <li v-for="[point, images] in sellingPoints" :key="point">
            <strong>{{ point }}</strong>
            <a v-for="[imageId, label] in images" :key="imageId" :href="'#plan-' + imageId">{{ label }}</a>
          </li>
        </ul>
        <p v-else>{{ result.plan.omissions.find(entry => ['SELLING_POINT', '卖点图'].includes(entry.type))?.reason
          || '这份计划没有单列购买理由。' }}</p>
      </section>
      <div class="plan-grid">
        <article v-for="(image, index) in result.plan.images" :key="image.imageId" :id="'plan-' + image.imageId" class="planned-image">
          <div class="plan-card-title">
            <span aria-hidden="true">{{ String(index + 1).padStart(2, '0') }}</span>
            <h4>{{ imageTypeLabels.get(image.type) ?? image.type }}</h4>
          </div>
          <div v-if="editingId !== image.imageId" class="plan-actions">
            <span v-if="isModified(image)" class="edit-status">已手动修改</span>
            <button type="button" :disabled="automatic || Boolean(pending || editingId)" @click="openEditor(image.imageId)">编辑</button>
            <button v-if="isModified(image) && originals.has(image.imageId)" type="button"
              :disabled="automatic || Boolean(pending || editingId)" @click="publishEdit(image.imageId, null)">恢复模型原文</button>
          </div>
          <p v-if="actionImageId === image.imageId && pending === 'edit'" role="status">正在保存这张图的规划…</p>
          <p v-if="actionImageId === image.imageId && error" role="alert">
            {{ error }}
            <button type="button" :disabled="Boolean(pending)" @click="loadPlan('read')">重新载入已保存计划</button>
          </p>
          <PlanEditor v-if="editingId === image.imageId" :image="image" :type-labels="imageTypeLabels" :state="result" :busy="Boolean(pending)"
            @save="publishEdit(image.imageId, $event)" @cancel="finishEditing" />
          <template v-else>
            <p v-if="image.covers?.length">
              同时覆盖 {{ coverageLabels(image.covers) }}
            </p>
            <p>{{ image.objective }}</p>
            <p>{{ image.composition }}</p>
            <p>
              <a :href="materialUrl(image.materialId)" target="_blank" rel="noreferrer">
                {{ image.materialId === 'sku' ? '查看规格原图' : '查看素材 ' + image.materialId }}
              </a>
            </p>
            <ul class="captions">
              <li v-for="(caption, index) in image.copy" :key="index">
                <p v-if="caption.sellingPoint">卖点 · {{ caption.sellingPoint }}</p>
                <strong v-if="caption.text" lang="ru">{{ caption.text }}</strong>
                <details v-if="factsById.has(caption.factId)">
                  <summary>
                    来源 · {{ factsById.get(caption.factId).attribute }}
                    <span v-if="factsById.get(caption.factId).status === 'OBSERVED'"> · 模型识别</span>
                  </summary>
                  <ul>
                    <li v-for="(source, sourceIndex) in factsById.get(caption.factId).evidence" :key="sourceIndex">
                      <a v-if="source.position" :href="materialUrl(source.reference)" target="_blank" rel="noreferrer">
                        {{ source.reference }} · {{ source.position }}
                      </a>
                      <code v-else>{{ source.reference }}</code>
                      <span> · {{ source.excerpt }}</span>
                    </li>
                  </ul>
                </details>
              </li>
            </ul>
          </template>
        </article>
      </div>
      <section v-if="result.plan.omissions.length" class="omissions">
        <h4>省略的图型</h4>
        <ul>
          <li v-for="entry in result.plan.omissions" :key="entry.type">
            <strong>{{ imageTypeLabels.get(entry.type) ?? entry.type }}</strong> · {{ entry.reason }}
          </li>
        </ul>
      </section>
    </template>
  </section>
  <SkuGeneration v-if="result && outputOpened" v-show="stage === 'output'" ref="generationPanel" :key="generationKey"
    :sku-path="result.skuPath" :images="result.plan.images"
    @busy="emit('outputBusy', $event)" @reviewed="emit('reviewed', $event)" />
</template>

<style scoped>
.selling-points {
  margin-block: 1rem;
  padding: 1rem;
  border-left: 3px solid #55754b;
  background: #f1f5eb;
}

.selling-points ul {
  margin: .5rem 0 0;
  padding-left: 1.25rem;
}

.selling-points a {
  display: inline-block;
  margin-inline-start: .75rem;
}

.planned-image {
  scroll-margin-top: 8rem;
}

.planning {
  margin-top: 1.75rem;
  border-top: 1px solid #d1dbdc;
}

.planned-image {
  margin: 1rem 0;
  padding: 0.85rem 1rem;
  border: 1px solid #d1dbdc;
  border-radius: 0.5rem;
  overflow-wrap: anywhere;
}

.plan-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: .5rem;
  margin-block: .65rem;
}

.planned-image h4 {
  margin: 0;
}

.planned-image p {
  margin: 0.55rem 0;
}

.captions {
  padding-left: 1.25rem;
}

.captions > li + li {
  margin-top: 0.6rem;
}

summary {
  padding-top: 0.25rem;
  color: #31546a;
  cursor: pointer;
}

.omissions {
  margin-bottom: 1.75rem;
}
</style>
