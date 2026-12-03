<script setup>
import { computed, nextTick, onBeforeUnmount, ref, shallowRef } from 'vue'
import { importProduct } from '../api/imports.js'
import { collectOffer } from '../api/offerLink.js'
import { runPreparationStep } from '../workflow/skuPreparation.js'
import OfferLinkForm from './OfferLinkForm.vue'
import ProductIntake from './ProductIntake.vue'
import SkuPicker from './SkuPicker.vue'
import SkuImage from './SkuImage.vue'
import LocalSkuAsset from './LocalSkuAsset.vue'
import SkuMaterialBundle from './SkuMaterialBundle.vue'
import SkuAnalysis from './SkuAnalysis.vue'
import SkuPlan from './SkuPlan.vue'
import WorkflowSteps from './WorkflowSteps.vue'

const product = ref(null)
const importId = ref(null)
const selected = ref(null)
const collecting = ref(false)
const switchingProduct = ref(false)
const error = ref('')
const currentStep = ref(0)
const completedSteps = ref(0)
const materialPanel = ref(null)
const factsPanel = ref(null)
const planPanel = ref(null)
const preparationPanels = [materialPanel, factsPanel, planPanel]
const activeRun = shallowRef(null)
const retrying = ref(false)
const pausedStep = ref(null)
const factsBusy = ref(false)
const planBusy = ref(false)
const outputBusy = ref(false)
const activeSteps = computed(getActiveSteps)
const stages = [
  { id: 'material', name: '规格与素材', note: '选择 SKU，核对原图' },
  { id: 'facts', name: '商品事实', note: '分析图片，追溯依据', prerequisite: '待准备素材包' },
  { id: 'plan', name: '套图规划', note: '安排构图与俄语文案', prerequisite: '待提取商品事实' },
  { id: 'output', name: '成图与质检', note: '生成、返工与导出', prerequisite: '待生成套图计划' },
]

/**
 * 从素材开始展示新选定的规格，各阶段挂载后按顺序读回该 SKU 的产物。
 * @param {object|null} sku 用户选择的规格，重新导入时为空
 */
function selectSku(sku) {
  stopPreparation()
  factsBusy.value = false
  planBusy.value = false
  outputBusy.value = false
  selected.value = sku
  currentStep.value = 0
  completedSteps.value = 0
}

/** 合并自动流程与独立发起的分析、规划、生成和质检活动，供步骤条展示。 */
function getActiveSteps() {
  const automaticStep = activeRun.value ? currentStep.value : -1
  return [
    automaticStep === 0,
    automaticStep === 1 || factsBusy.value,
    automaticStep === 2 || planBusy.value,
    outputBusy.value,
  ]
}

/**
 * 从各阶段成功读取或保存的结果更新连续完成的步数，前置产物缺失时收回后续入口。
 * @param {number} index 报告结果的步骤序号，从零开始
 * @param {boolean} ready 当前阶段是否有可用结果
 */
function updateCompletion(index, ready) {
  if (index > completedSteps.value) {
    return
  }
  if (ready) {
    completedSteps.value = Math.max(completedSteps.value, index + 1)
    if (index === 2 && !activeRun.value) {
      pausedStep.value = null
    }
  } else {
    completedSteps.value = index
    currentStep.value = Math.min(currentStep.value, index)
  }
}

/**
 * 从步骤条或下一步入口进入已解锁的阶段。
 * @param {number} index 要进入的步骤序号
 */
function openStep(index) {
  if (!activeRun.value && index >= 0 && index < stages.length && index <= completedSteps.value) {
    currentStep.value = index
  }
}

/** 从已保存的规划进入成图区，并把这次点击交给当前 SKU 的整套生成入口。 */
function startPlannedImages() {
  const plan = planPanel.value
  if (!plan || plan.generationBlockReason || stages[currentStep.value].id !== 'plan') {
    return
  }
  const outputStep = currentStep.value + 1
  openStep(outputStep)
  if (currentStep.value === outputStep) {
    document.getElementById('production-steps')?.scrollIntoView({ block: 'start' })
    void plan.generatePlannedSet()
  }
}

/** 切换规格或离开工作台时终止本页编排，旧请求的完成回调不能启动下一阶段。 */
function stopPreparation() {
  activeRun.value?.abort()
  activeRun.value = null
  pausedStep.value = null
  retrying.value = false
}

/**
 * 按素材、视觉分析、规划顺序执行当前规格的操作。失败阶段自动再试一次，随后交给用户处理。
 * @param {number} [startStep] 首次从素材开始，人工继续时从暂停阶段开始
 */
async function prepareToPlan(startStep = 0) {
  if (!selected.value || activeRun.value) {
    return
  }
  if (completedSteps.value >= 3) {
    openStep(2)
    return
  }
  const run = new AbortController()
  activeRun.value = run
  pausedStep.value = null
  try {
    for (let step = Math.min(startStep, completedSteps.value); step < preparationPanels.length; step++) {
      currentStep.value = step
      retrying.value = false
      // 上一步保存成功后才会挂载下一张面板；等待 Vue 切换再调用该阶段的实际入口。
      await nextTick()
      if (run.signal.aborted) {
        return
      }
      if (step > 0) {
        document.getElementById('production-steps')?.scrollIntoView({ block: 'start' })
      }
      const panel = preparationPanels[step].value
      const ready = await runPreparationStep(panel.prepareForPlan, run.signal, () => {
        retrying.value = true
      })
      if (run.signal.aborted) {
        return
      }
      if (!ready) {
        pausedStep.value = step
        return
      }
    }
  } finally {
    if (activeRun.value === run) {
      activeRun.value = null
      retrying.value = false
    }
  }
}

onBeforeUnmount(stopPreparation)

/**
 * 从详情链接采集并保存商品快照，成功后才切换当前商品。
 * @param {string} link 工作台输入的 1688 详情链接
 */
async function importOffer(link) {
  if (!link || collecting.value) {
    return
  }
  collecting.value = true
  error.value = ''
  try {
    const snapshot = await collectOffer(link)
    const imported = await importProduct(snapshot)
    importId.value = imported.importId
    product.value = imported.product
    selectSku(null)
    switchingProduct.value = false
  } catch (failure) {
    error.value = failure.message
  } finally {
    collecting.value = false
  }
}
</script>

<template>
  <ProductIntake v-if="!product" :collecting="collecting" :stages="stages" :error="error" @collect="importOffer" />
  <section v-if="product" class="project">
    <div class="project-heading">
      <div>
        <p class="eyebrow">PRODUCT WORKSPACE</p>
        <h1>{{ product.productName }}</h1>
        <a v-if="product.sourceUrl" :href="product.sourceUrl" target="_blank" rel="noreferrer">查看 1688 商品页 ↗</a>
      </div>
      <button type="button" :disabled="collecting" :aria-expanded="switchingProduct"
        @click="switchingProduct = !switchingProduct">导入其他商品</button>
    </div>
    <div v-if="switchingProduct" class="other-product">
      <OfferLinkForm :collecting="collecting" @collect="importOffer" />
    </div>
    <p v-if="error" role="alert">{{ error }}</p>
    <WorkflowSteps :steps="stages" :current="currentStep" :completed="completedSteps"
      :active-steps="activeSteps" :busy="Boolean(activeRun)" @select="openStep" />
    <div v-if="selected" class="stage-toolbar">
      <p class="selected-context">
        当前规格 <b>{{ selected.name }}</b> <code>SKU {{ selected.skuId }}</code>
      </p>
      <div class="stage-actions">
        <button
          v-if="currentStep === 0"
          type="button"
          class="workflow-continue"
          :disabled="Boolean(activeRun) || !materialPanel || materialPanel.loading"
          @click="prepareToPlan()"
        >
          {{ completedSteps >= 3 ? '查看已保存的套图计划' : '一键生成套图计划' }}
        </button>
        <template v-if="!activeRun && currentStep < completedSteps && currentStep + 1 < stages.length">
          <button
            v-if="stages[currentStep + 1].id === 'output'"
            type="button"
            class="workflow-continue"
            :disabled="!planPanel || Boolean(planPanel.generationBlockReason)"
            @click="startPlannedImages"
          >
            {{ planPanel?.generationBlockReason || '下一步 · 生成整套并质检' }}
            <span aria-hidden="true">→</span>
          </button>
          <a v-else class="workflow-continue" href="#production-steps" @click="openStep(currentStep + 1)">
            下一步 · {{ stages[currentStep + 1].name }} <span aria-hidden="true">→</span>
          </a>
        </template>
      </div>
      <p v-if="currentStep === 0 && completedSteps < 3 && !activeRun" class="plan-help">
        自动准备素材、分析商品事实并生成计划，完成后可逐图编辑。
      </p>
    </div>
    <p v-if="activeRun" role="status" class="preparation-status">
      {{ stages[currentStep].name }} · {{ retrying ? '首次未成功，正在自动重试（1/1）' : '自动处理中' }}
    </p>
    <div v-else-if="pausedStep === currentStep" class="preparation-status">
      <p role="alert">{{ stages[currentStep].name }}自动重试后仍未完成，流程已暂停。</p>
      <button type="button" @click="prepareToPlan(pausedStep)">从这一步继续</button>
    </div>
    <div v-show="currentStep === 0" class="columns">
      <SkuPicker :key="importId" :model-value="selected" :skus="product.skus" @update:model-value="selectSku" />
      <aside :key="selected?.skuId" class="asset-preview panel" aria-live="polite">
        <h2>规格原图</h2>
        <template v-if="selected">
          <SkuImage :key="selected.skuId" :sku="selected" detail />
          <p>{{ selected.name }}<small>SKU {{ selected.skuId }}</small></p>
          <LocalSkuAsset :key="importId + ':' + selected.skuId" :import-id="importId" :sku-id="selected.skuId" />
          <SkuMaterialBundle ref="materialPanel" :key="'bundle:' + importId + ':' + selected.skuId"
            :import-id="importId" :sku-id="selected.skuId" @ready="updateCompletion(0, $event)" />
        </template>
        <p v-else class="empty-preview">选择一个规格，核对对应原图。</p>
      </aside>
    </div>
    <SkuAnalysis v-if="selected && completedSteps >= 1" v-show="currentStep === 1" ref="factsPanel" :automatic="Boolean(activeRun)"
      :key="'analysis:' + importId + ':' + selected.skuId" :import-id="importId" :sku-id="selected.skuId"
      @busy="factsBusy = $event" @ready="updateCompletion(1, $event)" />
    <SkuPlan v-if="selected && completedSteps >= 2" :stage="stages[currentStep].id" ref="planPanel" :automatic="Boolean(activeRun)"
      :key="'plan:' + importId + ':' + selected.skuId" :import-id="importId" :sku-id="selected.skuId"
      @busy="planBusy = $event" @output-busy="outputBusy = $event"
      @ready="updateCompletion(2, $event)" @reviewed="updateCompletion(3, $event)" />
  </section>
</template>
