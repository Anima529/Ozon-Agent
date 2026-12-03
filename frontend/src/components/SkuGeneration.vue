<script setup>
import { computed, onMounted, onUnmounted, ref, shallowReactive, watch } from 'vue'
import { requestGeneration, requestImageReview, requestRegeneration, streamImageBatch } from '../api/generation.js'
import SkuImageReview from './SkuImageReview.vue'
import SkuSetDownload from './SkuSetDownload.vue'

const props = defineProps({
  skuPath: { type: String, required: true },
  images: { type: Array, required: true },
})

const version = ref('')
const emit = defineEmits(['reviewed', 'busy'])
const statuses = ref({})
const errors = ref({})
const renderUpdates = ref({})
const queryRetryAt = ref({})
const reviewErrors = ref({})
const reviewRetryAt = new Map()
const readError = ref('')
const startingSet = ref(false)
const currentTime = ref(Date.now())
const completed = computed(countComplete)
const hasReadyImages = computed(hasUnstartedImages)
// 只跟踪映射的增删，保留每批操作对象的身份，以便识别迟到的响应。
const active = shallowReactive(new Map())
const reviewing = shallowReactive(new Map())
const panelConnection = new AbortController()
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
let progressRequest = null

/** 检查当前计划中的所有成图是否都已生成且通过质检。 */
function allImagesApproved() {
  return props.images.length > 0 && props.images.every(image => {
    const state = statuses.value[image.imageId]
    return state?.status === 'COMPLETE' && state.review?.status === 'PASSED'
  })
}

/**
 * 将最新成图版本的质检完成情况同步到步骤条。
 * @param {boolean} approved 全部成图均已通过质检
 */
function reportReviewCompletion(approved) {
  emit('reviewed', approved)
}

watch(allImagesApproved, reportReviewCompletion, { immediate: true })

/** 汇总本套仍在生成、等待领取或质检的图片，暂停等待人工处理的单图不占用活动状态。 */
function hasActiveImageWork() {
  if (startingSet.value || active.size || reviewing.size) {
    return true
  }
  return props.images.some(image => {
    const state = statuses.value[image.imageId]
    return needsAutomaticQuery(image.imageId)
      || (state?.status === 'COMPLETE' && state.review?.status === 'CHECKING' && !reviewErrors.value[reviewKey(image.imageId)])
  })
}

/**
 * 把整套图片的实际运行状态同步到顶部步骤条。
 * @param {boolean} busy 当前规格是否还有在途的生图、查询或质检
 */
function reportImageActivity(busy) {
  emit('busy', busy)
}

watch(hasActiveImageWork, reportImageActivity, { immediate: true })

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

/**
 * 读取本地进度。并行操作可能在请求期间完成，只合并其间没有更新的卡片。
 *
 * @param {string} [onlyImageId] 响应丢失时只恢复这张图，首次打开时读取全部
 * @returns {Promise<boolean>} 已读回当前计划的有效进度时为真
 */
async function restoreGeneration(onlyImageId) {
  const before = { ...statuses.value }
  try {
    const view = await requestGeneration(props.skuPath)
    if (!mounted) {
      return false
    }
    if (version.value && version.value !== view.planVersion) {
      readError.value = '套图计划已变更，请重新打开当前规格。'
      return false
    }
    version.value = view.planVersion
    readError.value = ''
    for (const image of view.images) {
      const id = image.imageId
      if ((!onlyImageId || onlyImageId === id) && statuses.value[id] === before[id]) {
        statuses.value[id] = image
      }
    }
    checkBackgroundActions()
    return true
  } catch (error) {
    readError.value = error.message
    return false
  }
}

/**
 * 首次进入成图区与点击整套生成可同时发生，共用同一个在途的进度读取请求。
 * @returns {Promise<boolean>} 当前规格和版本的逐图状态是否已读回
 */
function readSetProgress() {
  if (!progressRequest) {
    progressRequest = restoreGeneration().finally(() => {
      progressRequest = null
    })
  }
  return progressRequest
}

/** 按当前已保存的状态一次提交所有待生成图，进行中的图继续查询，已发布的图沿用原有质检流程。 */
async function startImageSet() {
  if (startingSet.value) {
    return
  }
  startingSet.value = true
  try {
    const restored = await readSetProgress()
    if (mounted && restored) {
      generateImages(props.images)
    }
  } finally {
    startingSet.value = false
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
    if (canStartImage(image.imageId) && !active.has(image.imageId)) {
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
  if (active.get(imageId)?.action === 'QUERY') {
    return '正在查询原操作'
  }
  if (active.get(imageId)?.action === 'REGENERATE') {
    return '正在提交新请求'
  }
  const seconds = Math.ceil((nextQueryTime(imageId) - currentTime.value) / 1000)
  if (seconds > 0) {
    return `${seconds} 秒后自动查询`
  }
  return '等待自动查询'
}

/**
 * 把用户选定的全部待生成图片一次交给后端，单图也使用同一流程。
 *
 * @param {object[]} images 用户选择生成的计划图
 */
function generateImages(images) {
  const ids = images.map(image => image.imageId).filter(canStartImage)
  void runBatch('GENERATE', ids)
}

/**
 * 同批只占一个浏览器连接。跟踪各图独立的生成及质检阶段，避免重复点击和轮询重叠。
 *
 * @param {'GENERATE'|'QUERY'|'REVIEW'} action 当前批次的操作
 * @param {string[]} ids 本次计划处理的图片编号
 */
async function runBatch(action, ids) {
  if (!mounted || !version.value) {
    return
  }
  const pending = new Set()
  const reviewKeys = new Map()
  const batchId = { action }
  for (const id of ids) {
    if (action === 'REVIEW') {
      const key = reviewKey(id)
      if (active.has(id) || reviewing.has(key)) {
        continue
      }
      reviewing.set(key, batchId)
      reviewKeys.set(id, key)
    } else {
      if (active.has(id)) {
        continue
      }
      active.set(id, batchId)
      errors.value[id] = ''
    }
    pending.add(id)
  }
  if (!pending.size) {
    return
  }

  /**
   * 释放本批持有的质检标记。若同图已开始其他请求，保留新请求的进度。
   *
   * @param {string} id 已结束的计划图编号
   */
  function releaseReview(id) {
    const key = reviewKeys.get(id)
    if (reviewing.get(key) === batchId) {
      reviewing.delete(key)
    }
    reviewKeys.delete(id)
  }

  /**
   * 应用单图事件，收到成图即释放该图的生成状态，质检继续跟踪同一个版本。
   *
   * @param {object} update 服务端返回的生成状态、质检结果或单图错误
   */
  function receive(update) {
    if (!mounted) {
      return
    }
    const id = update.imageId
    if (pending.delete(id) && action !== 'REVIEW') {
      if (active.get(id) !== batchId) {
        // 用户已经重新提交，该查询的结果不能清除新版的忙碌状态或覆盖卡片。
        return
      }
      active.delete(id)
      if (action === 'QUERY') {
        queryRetryAt.value[id] = Date.now() + (update.error ? FAILED_QUERY_DELAY_MS : QUERY_TICK_MS)
      }
    }

    if (update.image) {
      // 读取已有成图时，不能覆盖同一页面刚开始的返工或已切换的布局版本。
      if (action === 'REVIEW') {
        const stale = active.has(id) || reviewKeys.get(id) !== reviewKey(id)
        releaseReview(id)
        if (stale) {
          return
        }
      }
      statuses.value[id] = update.image
      if (update.reviewRevision) {
        const key = reviewKey(id)
        reviewKeys.set(id, key)
        reviewing.set(key, batchId)
      }
      return
    }

    const key = reviewKeys.get(id)
    if (key) {
      if (key === reviewKey(id)) {
        if (update.report) {
          applyReport(id, key, update.report)
        } else {
          reviewErrors.value[key] = update.error
        }
      }
      releaseReview(id)
    } else if (!update.reviewRevision && update.error) {
      errors.value[id] = update.error
    }
  }

  try {
    await streamImageBatch(props.skuPath, version.value, action, [...pending], receive, panelConnection.signal)
  } catch (error) {
    if (mounted) {
      for (const id of pending) {
        if (active.get(id) === batchId) {
          errors.value[id] = error.message
          queryRetryAt.value[id] = Date.now() + FAILED_QUERY_DELAY_MS
        }
      }
      for (const key of reviewKeys.values()) {
        reviewErrors.value[key] = error.message
      }
      // 连接中断只读回已落盘的进度，禁止据此重新提交首次生成。
      await restoreGeneration()
    }
  } finally {
    if (action !== 'REVIEW') {
      for (const id of pending) {
        if (active.get(id) === batchId) {
          active.delete(id)
        }
      }
    }
    for (const id of reviewKeys.keys()) {
      releaseReview(id)
    }
  }
}

/**
 * 判断卡片上是否应该显示替换原操作的确认提示。
 *
 * @param {string} imageId 计划图编号
 * @returns {boolean} 原请求仍可能被供应商处理时为 true
 */
function isAwaitingProvider(imageId) {
  const status = statuses.value[imageId]?.status
  return status === 'WAITING' || status === 'UNCONFIRMED'
}

/**
 * 判断卡片能否接受一次手动提交。查询进行中仍可用新版本接替，提交期间拦截连点。
 *
 * @param {string} imageId 计划图编号
 * @returns {boolean} 后端允许且该卡片可以接受本次操作时为 true
 */
function canSubmitRevision(imageId) {
  return statuses.value[imageId]?.canRegenerate
    && (!active.has(imageId) || (isAwaitingProvider(imageId) && active.get(imageId)?.action === 'QUERY'))
}

/**
 * 提交当前图片的一次明确返工。替换等待中的请求前说明计费影响，取消时保留原来的查询。
 *
 * @param {string} imageId 要重新生成的计划图编号
 */
async function regenerateImage(imageId) {
  const current = statuses.value[imageId]
  if (!canSubmitRevision(imageId)) {
    return
  }
  const replacePending = isAwaitingProvider(imageId)
  if (replacePending && !window.confirm('重新提交这张图？原请求可能仍在生成，两次请求都可能计费。确认后，工作台将跟踪新请求。')) {
    return
  }
  active.set(imageId, { action: 'REGENERATE' })
  delete queryRetryAt.value[imageId]
  errors.value[imageId] = ''
  try {
    statuses.value[imageId] = await requestRegeneration(
      props.skuPath, imageId, version.value, current.attemptId, window.crypto.randomUUID(), replacePending,
    )
  } catch (error) {
    errors.value[imageId] = error.message
    await restoreGeneration(imageId)
  } finally {
    active.delete(imageId)
    checkReadyReviews()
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
 * 保存当前成图的审核结果；其他工作台仍在质检时按间隔再读。
 *
 * @param {string} imageId 当前图编号
 * @param {string} key 请求对应的版本键
 * @param {object} report 后端返回的质检报告
 */
function applyReport(imageId, key, report) {
  statuses.value[imageId] = { ...statuses.value[imageId], review: report }
  reviewErrors.value[key] = ''
  if (report.status === 'CHECKING') {
    reviewRetryAt.set(key, Date.now() + REVIEW_PENDING_POLL_MS)
  } else {
    reviewRetryAt.delete(key)
  }
}

/**
 * 用户明确重试某张图的技术失败，只向原成图版本发起质检。
 *
 * @param {string} imageId 已完成的图片编号
 */
async function retryImageReview(imageId) {
  const key = reviewKey(imageId)
  const state = statuses.value[imageId]
  if (reviewing.has(key) || state?.status !== 'COMPLETE') {
    return
  }
  reviewing.set(key, true)
  reviewErrors.value[key] = ''
  try {
    const report = await requestImageReview(props.skuPath, imageId, version.value, state.artifactRevision, true)
    if (mounted && key === reviewKey(imageId)) {
      applyReport(imageId, key, report)
    }
  } catch (error) {
    reviewErrors.value[key] = error.message
  } finally {
    reviewing.delete(key)
  }
}

/** 工作台打开或恢复时，一次提交所有已发布且缺少质检报告的成图。 */
function checkReadyReviews() {
  const ids = []
  for (const image of props.images) {
    const id = image.imageId
    const state = statuses.value[id]
    const key = reviewKey(id)
    if (state?.status === 'COMPLETE' && state.artifactRevision && (!state.review || state.review.status === 'CHECKING')
      && !reviewErrors.value[key] && Date.now() >= (reviewRetryAt.get(key) ?? 0)) {
      ids.push(id)
    }
  }
  void runBatch('REVIEW', ids)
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
  if (!file || active.has(image.imageId) || !version.value) {
    return
  }

  try {
    const layout = JSON.parse(await file.text())
    if (!layout || typeof layout !== 'object' || Array.isArray(layout)) {
      throw new Error('布局文件须包含当前图片的裁切或测量线。')
    }
    saveImageLayout(image, layout)
  } catch (error) {
    errors.value[image.imageId] = error instanceof SyntaxError ? '布局文件不是有效的 JSON。' : error.message
  }
}

/**
 * 请求用已保存的底图和几何位置重新排版。
 *
 * @param {object} image 当前图片的计划
 */
function redesignImage(image) {
  saveImageLayout(image, { redesign: true })
}

/**
 * 保存单图布局并刷新工作台上的成图预览。
 *
 * @param {object} image 当前图片的计划
 * @param {object} layout 待提交的原图布局或重新排版请求
 */
async function saveImageLayout(image, layout) {
  const id = image.imageId
  if (active.has(id)) {
    return
  }
  active.set(id, { action: 'LAYOUT' })
  errors.value[id] = ''
  try {
    statuses.value[id] = await requestGeneration(props.skuPath, id, version.value, layout)
    renderUpdates.value[id] = (renderUpdates.value[id] ?? 0) + 1
  } catch (error) {
    errors.value[id] = error.message
  } finally {
    active.delete(id)
    checkReadyReviews()
  }
}

/** 刷新倒计时，到期的原操作各自查询，远端要求的等待期间不占请求名额。 */
function checkWaitingImages() {
  currentTime.value = Date.now()
  const ids = []
  for (const image of props.images) {
    const id = image.imageId
    if (needsAutomaticQuery(id) && currentTime.value >= nextQueryTime(id)) {
      ids.push(id)
    }
  }
  void runBatch('QUERY', ids)
}

/** 同时推进原生图查询与已完成成图的质检。 */
function checkBackgroundActions() {
  checkWaitingImages()
  checkReadyReviews()
}

/** 加载当前规格的生成记录，并定时检查等待的生成和质检。 */
function startGenerationPanel() {
  queryClock = window.setInterval(checkBackgroundActions, QUERY_TICK_MS)
  void readSetProgress()
}

/** 离开当前规格时关闭倒计时和进度连接，后端已接受的本批操作继续保存。 */
function stopSubmitting() {
  mounted = false
  panelConnection.abort()
  window.clearInterval(queryClock)
}

defineExpose({ startImageSet })
onMounted(startGenerationPanel)
onUnmounted(stopSubmitting)
</script>

<template>
  <section class="generation work-panel">
    <h3>套图生成</h3>
    <p v-if="startingSet" role="status">正在读取生成进度，准备提交待生成的图片…</p>
    <p v-if="readError" role="alert">
      {{ readError }}
      <button type="button" :disabled="startingSet" @click="startImageSet">重试并继续生成整套</button>
    </p>
    <template v-if="version">
      <div class="generation-progress">
        <p role="status">已完成 {{ completed }} / {{ images.length }} 张。</p>
        <progress v-if="images.length" aria-label="已生成图片" :value="completed" :max="images.length"></progress>
      </div>
      <p>每张新图的构图、俄语和标注由图像模型生成。每次重新生成会为该图提交一次新请求。</p>
      <button type="button" :disabled="startingSet || !hasReadyImages" @click="startImageSet">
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
            <template v-if="active.has(image.imageId)">处理中</template>
            <template v-else>{{ stateLabels[statuses[image.imageId]?.status] }}</template>
          </span>
          <small v-if="statuses[image.imageId]?.legacyLayout">（历史排版）</small>
        </h4>
        <button v-if="canStartImage(image.imageId)" type="button" :disabled="active.has(image.imageId)" @click="generateImages([image])">
          用模型生成此图
        </button>
        <p v-if="needsAutomaticQuery(image.imageId)">{{ automaticQueryLabel(image.imageId) }}</p>
        <button
          v-if="statuses[image.imageId]?.status === 'UNCONFIRMED'"
          type="button"
          :disabled="active.has(image.imageId)"
          @click="runBatch('QUERY', [image.imageId])"
        >
          {{ active.get(image.imageId)?.action === 'QUERY' ? '正在查询原操作' : '再次查询原操作' }}
        </button>
        <button
          v-if="statuses[image.imageId]?.canRegenerate"
          type="button"
          :disabled="!canSubmitRevision(image.imageId)"
          @click="regenerateImage(image.imageId)"
        >
          {{ isAwaitingProvider(image.imageId) ? '重新提交这张图' : '重新生成' }}
        </button>
        <button
          v-if="statuses[image.imageId]?.status === 'COMPLETE' && statuses[image.imageId]?.legacyLayout"
          type="button"
          :disabled="active.has(image.imageId)"
          @click="redesignImage(image)"
        >
          重新排版（复用底图）
        </button>
        <label v-if="image.sourceMode === 'ORIGINAL_LAYOUT' && statuses[image.imageId]?.legacyLayout" class="layout-import">
          应用原图布局
          <input
            type="file"
            accept=".json,application/json"
            :disabled="active.has(image.imageId)"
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
          :busy="reviewing.has(reviewKey(image.imageId))"
          :error="reviewErrors[reviewKey(image.imageId)]"
          :previous="statuses[image.imageId]?.status !== 'COMPLETE'"
          :can-retry="statuses[image.imageId]?.status === 'COMPLETE'"
          @retry="retryImageReview(image.imageId)"
          @saved="statuses[image.imageId] = { ...statuses[image.imageId], review: $event }"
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
