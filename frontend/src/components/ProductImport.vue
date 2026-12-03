<script setup>
import { ref } from 'vue'
import { importProduct } from '../api/imports.js'
import { collectOffer } from '../api/offerLink.js'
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
  selected.value = sku
  currentStep.value = 0
  completedSteps.value = 0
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
  if (index >= 0 && index < stages.length && index <= completedSteps.value) {
    currentStep.value = index
  }
}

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
    <WorkflowSteps :steps="stages" :current="currentStep" :completed="completedSteps" @select="openStep" />
    <p v-if="selected && currentStep > 0" class="selected-context">
      当前规格 <b>{{ selected.name }}</b> <code>SKU {{ selected.skuId }}</code>
    </p>
    <div v-show="currentStep === 0" class="columns">
      <SkuPicker :key="importId" :model-value="selected" :skus="product.skus" @update:model-value="selectSku" />
      <aside class="asset-preview panel" aria-live="polite">
        <h2>规格原图</h2>
        <template v-if="selected">
          <SkuImage :key="selected.skuId" :sku="selected" detail />
          <p>{{ selected.name }}<small>SKU {{ selected.skuId }}</small></p>
          <LocalSkuAsset :key="importId + ':' + selected.skuId" :import-id="importId" :sku-id="selected.skuId" />
          <SkuMaterialBundle :key="'bundle:' + importId + ':' + selected.skuId" :import-id="importId" :sku-id="selected.skuId"
            @ready="updateCompletion(0, $event)" />
        </template>
        <p v-else class="empty-preview">选择一个规格，核对对应原图。</p>
      </aside>
    </div>
    <SkuAnalysis v-if="selected && completedSteps >= 1" v-show="currentStep === 1"
      :key="'analysis:' + importId + ':' + selected.skuId" :import-id="importId" :sku-id="selected.skuId"
      @ready="updateCompletion(1, $event)" />
    <SkuPlan v-if="selected && completedSteps >= 2" :stage="stages[currentStep].id"
      :key="'plan:' + importId + ':' + selected.skuId" :import-id="importId" :sku-id="selected.skuId"
      @ready="updateCompletion(2, $event)" @reviewed="updateCompletion(3, $event)" />
    <div v-if="currentStep < completedSteps && currentStep + 1 < stages.length" class="workflow-continue">
      <a href="#production-steps" @click="openStep(currentStep + 1)">
        下一步 · {{ stages[currentStep + 1].name }} <span aria-hidden="true">→</span>
      </a>
    </div>
  </section>
</template>
