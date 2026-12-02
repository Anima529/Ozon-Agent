<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { queryGeneration, requestGeneration, requestImageReview, requestRegeneration } from '../api/generation.js'
import SkuImageReview from './SkuImageReview.vue'
import SkuSetDownload from './SkuSetDownload.vue'

const props = defineProps({
  skuPath: { type: String, required: true },
  images: { type: Array, required: true },
})

const version = ref('')
const statuses = ref({})
const errors = ref({})
const renderUpdates = ref({})
const active = ref('')
const querying = ref('')
const queryRetryAt = ref({})
const reviewing = ref('')
const reviewErrors = ref({})
const reviewRetryAt = new Map()
const readError = ref('')
const currentTime = ref(Date.now())
const completed = computed(countComplete)
const hasReadyImages = computed(hasUnstartedImages)
const QUERY_TICK_MS = 1000
const FAILED_QUERY_DELAY_MS = 10_000
const REVIEW_PENDING_POLL_MS = 5_000
const stateLabels = {
  NOT_STARTED: '待生成',
  WAITING: '等待模型返回图片',
  UNCONFIRMED: '查询暂停 · 原操作待确认',
  BASE_READY: '等待保存图片',
  COMPLETE: '已生成',
  FAILED: '生成失败',
  NEEDS_REVIEW: '需核查',
}
const typeLabels = new Map(Object.entries({
  MAIN: '主图',
  DETAIL: '细节图',
  SELLING_POINT: '卖点图',
  FUNCTION: '功能图',
  DIMENSION: '尺寸图',
  SCENE: '场景图',
}))
let mounted = true
let queryClock

/**
 * 统计可以查看和下载的成图。
 *
 * @returns {number} 已完成图片张数
 */
function countComplete() {
  return Object.values(statuses.value).filter(isComplete).length
}

/**
 * 判断状态是否已经有完整 PNG。
 *
 * @param {object} state 单图已保存的状态
 * @returns {boolean} 图片落盘后返回 true
 */
function isComplete(state) {
  return state.status === 'COMPLETE'
}

/** 读取当前计划摘要和所有单图进度，页面恢复时只读本地记录。 */
async function restoreGeneration() {
  try {
    const view = await requestGeneration(props.skuPath)
    version.value = view.planVersion
    for (const image of view.images) {
      statuses.value[image.imageId] = image
    }
  } catch (error) {
    readError.value = error.message
  }
}

/**
 * 判断这张图是否可首次启动。已提交过的图片由自动查询处理。
 *
 * @param {string} imageId 计划图片编号
 * @returns {boolean} 图片尚无操作记录时为 true
 */
function canStartImage(imageId) {
  return statuses.value[imageId]?.status === 'NOT_STARTED'
}

/**
 * 读取供应商查询间隔和前端失败后重试时间中较晚的一项。
 *
 * @param {string} imageId 计划图片编号
 * @returns {number} 下一次可发起查询的 Unix 毫秒时间
 */
function nextQueryTime(imageId) {
  const supplierTime = statuses.value[imageId]?.nextCheckAt ?? 0
  const retryTime = queryRetryAt.value[imageId] ?? 0
  return Math.max(supplierTime, retryTime)
}

/**
 * 判断该图是否已有操作且仍需自动查询或保存。
 *
 * @param {string} imageId 计划图片编号
 * @returns {boolean} 正在等待供应商结果或等待保存图片时为 true
 */
function needsAutomaticQuery(imageId) {
  const status = statuses.value[imageId]?.status
  return status === 'WAITING' || status === 'BASE_READY'
}

/**
 * 判断整套中是否有至少一张尚未生成的图片。
 *
 * @returns {boolean} 有图可以首次提交时为 true
 */
function hasUnstartedImages() {
  for (const image of props.images) {
    if (canStartImage(image.imageId)) {
      return true
    }
  }
  return false
}

/**
 * 在查询间隔和查询进行中显示当前动作，避免等待期间重复提交。
 *
 * @param {string} imageId 单图编号
 * @returns {string} 自动查询或保存的等待说明
 */
function automaticQueryLabel(imageId) {
  if (querying.value === imageId) {
    return '正在查询原操作'
  }
  const seconds = Math.ceil((nextQueryTime(imageId) - currentTime.value) / 1000)
  if (seconds > 0) {
    return `${seconds} 秒后自动查询`
  }
  return '等待自动查询'
}

/**
 * 按计划顺序提交尚未开始的图。自动查询独立推进已提交的图。
 *
 * @param {object[]} images 用户明确选择提交的单图列表
 */
async function generateImages(images) {
  if (active.value || !version.value) {
    return
  }
  for (const image of images) {
    if (!mounted) {
      break
    }
    if (!canStartImage(image.imageId)) {
      continue
    }
    active.value = image.imageId
    errors.value[image.imageId] = ''
    try {
      statuses.value[image.imageId] = await requestGeneration(
        props.skuPath,
        image.imageId,
        version.value,
      )
    } catch (error) {
      errors.value[image.imageId] = error.message
    }
  }
  active.value = ''
}

/**
 * 复用这张图的计划提交新版。提交响应丢失时先读取服务端状态，避免直接再提交一次。
 *
 * @param {string} imageId 要重新生成的图片编号
 */
async function regenerateImage(imageId) {
  const current = statuses.value[imageId]
  if (active.value || !version.value || !current?.canRegenerate) {
    return
  }
  active.value = imageId
  errors.value[imageId] = ''
  try {
    const revisionId = window.crypto.randomUUID()
    statuses.value[imageId] = await requestRegeneration(
      props.skuPath,
      imageId,
      version.value,
      current.attemptId,
      revisionId,
    )
  } catch (error) {
    errors.value[imageId] = error.message
    await restoreGeneration()
  } finally {
    active.value = ''
  }
}

/**
 * 只查询同一次操作。浏览器与后端通信失败时适当延后下一次查询。
 *
 * @param {string} imageId 已提交的单图编号
 */
async function queryImage(imageId) {
  querying.value = imageId
  errors.value[imageId] = ''
  try {
    statuses.value[imageId] = await queryGeneration(props.skuPath, imageId, version.value)
    queryRetryAt.value[imageId] = Date.now() + QUERY_TICK_MS
  } catch (error) {
    queryRetryAt.value[imageId] = Date.now() + FAILED_QUERY_DELAY_MS
    errors.value[imageId] = error.message
  } finally {
    querying.value = ''
  }
}

/**
 * 区分同一张计划图片的不同输出，旧版审核返回时不会覆盖新版状态。
 *
 * @param {string} imageId 当前计划图编号
 * @returns {string} 当前可见成图的审核键
 */
function reviewKey(imageId) {
  return `${imageId}:${statuses.value[imageId]?.artifactRevision ?? ''}:${renderUpdates.value[imageId] ?? 0}`
}

/**
 * 自动审核已发布成图，或按用户操作重试质检失败。其它页面正在审核时稍后读取结果。
 *
 * @param {string} imageId 已完成的图片编号
 * @param {boolean} retry 是否明确重试技术失败
 */
async function runImageReview(imageId, retry = false) {
  const revision = statuses.value[imageId]?.artifactRevision
  if (!mounted || !version.value || !revision || reviewing.value) {
    return
  }
  const key = reviewKey(imageId)
  reviewing.value = key
  reviewErrors.value[key] = ''
  try {
    const report = await requestImageReview(props.skuPath, imageId, version.value, revision, retry)
    if (mounted && key === reviewKey(imageId)) {
      statuses.value[imageId] = { ...statuses.value[imageId], review: report }
    }
    if (report.status === 'CHECKING') {
      reviewRetryAt.set(key, Date.now() + REVIEW_PENDING_POLL_MS)
    } else {
      reviewRetryAt.delete(key)
    }
  } catch (error) {
    reviewErrors.value[key] = error.message
  } finally {
    reviewing.value = ''
  }
}

/** 每次只启动一张已发布成图的质检，已保存的结论与失败记录保持可见。 */
function checkReadyReviews() {
  if (!mounted || !version.value || reviewing.value) {
    return
  }
  for (const image of props.images) {
    const imageId = image.imageId
    const state = statuses.value[imageId]
    const key = reviewKey(imageId)
    if (state?.status === 'COMPLETE' && state.artifactRevision && (!state.review || state.review.status === 'CHECKING')
      && !reviewErrors.value[key] && Date.now() >= (reviewRetryAt.get(key) ?? 0)) {
      void runImageReview(imageId)
      return
    }
  }
}

/**
 * 生成当前计划版本的文件访问路径。
 *
 * @param {string} id 单图编号
 * @param {'reference'|'output'} kind 文件类型
 * @param {string|undefined} revision 可指定要下载的已保存版本，默认使用当前预览版本
 * @returns {string} 可预览或保存的 PNG 地址
 */
function artifactUrl(id, kind, revision = statuses.value[id]?.artifactRevision) {
  const query = new URLSearchParams({ version: version.value })
  if (revision) {
    query.set('revision', revision)
  }
  if (kind === 'output') {
    query.set('layoutUpdate', renderUpdates.value[id] ?? 0)
  }
  return `${props.skuPath}/generation/${encodeURIComponent(id)}/${kind}?${query}`
}

/**
 * 应用选中的布局文件，生成新的单图版本并刷新预览。
 *
 * @param {Event} event 布局文件选择事件
 * @param {object} image 当前图片的计划
 */
async function applyImageLayout(event, image) {
  const input = event.currentTarget
  const file = input.files[0]
  input.value = ''
  if (!file || active.value || !version.value) {
    return
  }

  try {
    const layout = JSON.parse(await file.text())
    if (!layout || typeof layout !== 'object' || Array.isArray(layout)) {
      throw new Error('布局文件须包含当前图片的裁切或测量线。')
    }
    await saveImageLayout(image, layout)
  } catch (error) {
    errors.value[image.imageId] = error instanceof SyntaxError ? '布局文件不是有效的 JSON。' : error.message
  }
}

/**
 * 请求用已保存的底图和几何位置重新排版。
 *
 * @param {object} image 当前图片的计划
 */
async function redesignImage(image) {
  await saveImageLayout(image, { redesign: true })
}

/**
 * 保存单图布局并刷新工作台上的成图预览。
 *
 * @param {object} image 当前图片的计划
 * @param {object} layout 待提交的原图布局或重新排版请求
 */
async function saveImageLayout(image, layout) {
  if (active.value || !version.value) {
    return
  }
  active.value = image.imageId
  errors.value[image.imageId] = ''
  try {
    statuses.value[image.imageId] = await requestGeneration(props.skuPath, image.imageId, version.value, layout)
    renderUpdates.value[image.imageId] = (renderUpdates.value[image.imageId] ?? 0) + 1
  } catch (error) {
    errors.value[image.imageId] = error.message
  } finally {
    active.value = ''
  }
}

/** 刷新倒计时，优先查询等待时间最长的已到期操作。只允许一个自动查询在途。 */
function checkWaitingImages() {
  currentTime.value = Date.now()
  if (!mounted || !version.value || querying.value) {
    return
  }
  let nextImage = ''
  let earliestTime = Infinity
  for (const image of props.images) {
    const imageId = image.imageId
    if (imageId === active.value || !needsAutomaticQuery(imageId)) {
      continue
    }
    const queryTime = nextQueryTime(imageId)
    if (queryTime <= currentTime.value && queryTime < earliestTime) {
      nextImage = imageId
      earliestTime = queryTime
    }
  }
  if (nextImage) {
    void queryImage(nextImage)
  }
}

/** 同时推进原生图查询与已完成成图的质检。 */
function checkBackgroundActions() {
  checkWaitingImages()
  checkReadyReviews()
}

/** 加载当前规格的生成记录，并定时检查等待的生成和质检。 */
function startGenerationPanel() {
  queryClock = window.setInterval(checkBackgroundActions, QUERY_TICK_MS)
  void restoreGeneration()
}

/** 离开当前规格时关闭倒计时并停止提交套图后续图片，已提交单图仍可恢复。 */
function stopSubmitting() {
  mounted = false
  window.clearInterval(queryClock)
}

onMounted(startGenerationPanel)
onUnmounted(stopSubmitting)
</script>

<template>
  <section class="generation work-panel">
    <h3>套图生成</h3>
    <p v-if="readError" role="alert">{{ readError }}</p>
    <template v-if="version">
      <div class="generation-progress">
        <p role="status">已完成 {{ completed }} / {{ images.length }} 张。</p>
        <progress v-if="images.length" aria-label="已生成图片" :value="completed" :max="images.length"></progress>
      </div>
      <p>每张新图的构图、俄语和标注由图像模型生成。每次重新生成会为该图提交一次新请求。</p>
      <button type="button" :disabled="Boolean(active) || !hasReadyImages" @click="generateImages(images)">
        生成或继续整套
      </button>
      <SkuSetDownload
        :sku-path="skuPath"
        :version="version"
        :images="images"
        :statuses="statuses"
        :type-labels="typeLabels"
        @refresh="restoreGeneration"
      />
      <article v-for="image in images" :key="image.imageId" class="rendered-image">
        <h4>
          {{ typeLabels.get(image.type) ?? image.type }}
          <span class="render-label" :data-status="statuses[image.imageId]?.status">
            {{ active === image.imageId ? '处理中' : stateLabels[statuses[image.imageId]?.status] }}
          </span>
          <small v-if="statuses[image.imageId]?.legacyLayout">（历史排版）</small>
        </h4>
        <button v-if="canStartImage(image.imageId)" type="button" :disabled="Boolean(active)" @click="generateImages([image])">
          用模型生成此图
        </button>
        <p v-if="needsAutomaticQuery(image.imageId)">{{ automaticQueryLabel(image.imageId) }}</p>
        <button
          v-if="statuses[image.imageId]?.status === 'UNCONFIRMED'"
          type="button"
          :disabled="Boolean(querying) || Boolean(active)"
          @click="queryImage(image.imageId)"
        >
          {{ querying === image.imageId ? '正在查询原操作' : '再次查询原操作' }}
        </button>
        <button
          v-if="statuses[image.imageId]?.canRegenerate"
          type="button"
          :disabled="Boolean(active) || querying === image.imageId"
          @click="regenerateImage(image.imageId)"
        >
          重新生成
        </button>
        <button
          v-if="statuses[image.imageId]?.status === 'COMPLETE' && statuses[image.imageId]?.legacyLayout"
          type="button"
          :disabled="Boolean(active)"
          @click="redesignImage(image)"
        >
          重新排版（复用底图）
        </button>
        <label v-if="image.sourceMode === 'ORIGINAL_LAYOUT' && statuses[image.imageId]?.legacyLayout" class="layout-import">
          应用原图布局
          <input
            type="file"
            accept=".json,application/json"
            :disabled="Boolean(active)"
            @change="applyImageLayout($event, image)"
          >
        </label>
        <p v-if="errors[image.imageId]" role="alert">{{ errors[image.imageId] }}</p>
        <p v-else-if="statuses[image.imageId]?.message">{{ statuses[image.imageId].message }}</p>
        <div v-if="statuses[image.imageId]?.artifactRevision || statuses[image.imageId]?.status === 'COMPLETE'" class="comparison">
          <figure>
            <img :src="artifactUrl(image.imageId, 'reference')" :alt="`${typeLabels.get(image.type) ?? image.type}参考图`" loading="lazy">
            <figcaption>参考图</figcaption>
          </figure>
          <figure>
            <img :src="artifactUrl(image.imageId, 'output')" :alt="`${typeLabels.get(image.type) ?? image.type}成图`" loading="lazy">
            <figcaption>
              <a :href="artifactUrl(image.imageId, 'output')" :download="`${image.imageId}.png`">
                {{ statuses[image.imageId]?.status === 'COMPLETE' ? '下载成图' : '下载上一版成图' }}
              </a>
              <a
                v-if="statuses[image.imageId]?.previousArtifactRevision"
                class="previous-output"
                :href="artifactUrl(image.imageId, 'output', statuses[image.imageId].previousArtifactRevision)"
                :download="`${image.imageId}-previous.png`"
              >下载上一版</a>
            </figcaption>
          </figure>
        </div>
        <SkuImageReview
          v-if="statuses[image.imageId]?.artifactRevision"
          :key="reviewKey(image.imageId)"
          :sku-path="skuPath"
          :image-id="image.imageId"
          :version="version"
          :revision="statuses[image.imageId].artifactRevision"
          :report="statuses[image.imageId]?.review"
          :busy="reviewing === reviewKey(image.imageId)"
          :error="reviewErrors[reviewKey(image.imageId)]"
          :previous="statuses[image.imageId]?.status !== 'COMPLETE'"
          :can-retry="statuses[image.imageId]?.status === 'COMPLETE' && (!reviewing || reviewing === reviewKey(image.imageId))"
          @retry="runImageReview(image.imageId, true)"
          @saved="statuses[image.imageId].review = $event"
          @refresh="restoreGeneration"
        />
      </article>
    </template>
  </section>
</template>

<style scoped>
.generation {
  margin-block: 1.75rem;
  border-top: 1px solid #d1dbdc;
}

.rendered-image {
  padding: 0.75rem 0;
  border-bottom: 1px solid #d1dbdc;
}

.rendered-image h4 {
  margin: 0 0 0.5rem;
}

.layout-import {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 0.4rem;
  margin-block: 0.45rem;
  font-size: 0.9rem;
}

.comparison {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 1rem;
  margin-top: 0.75rem;
}

.comparison figure {
  margin: 0;
}

.previous-output {
  margin-inline-start: 0.75rem;
}

.comparison img {
  display: block;
  width: 100%;
  height: clamp(9rem, 32vw, 24rem);
  background: #f3f6f6;
  object-fit: contain;
}
</style>
