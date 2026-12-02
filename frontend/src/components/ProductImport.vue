<script setup>
import { ref } from 'vue'
import { importProduct } from '../api/imports.js'
import { collectOfferFile } from '../api/offerLink.js'
import OfferLinkForm from './OfferLinkForm.vue'
import ProductIntake from './ProductIntake.vue'
import SkuPicker from './SkuPicker.vue'
import SkuImage from './SkuImage.vue'
import LocalSkuAsset from './LocalSkuAsset.vue'
import SkuMaterialBundle from './SkuMaterialBundle.vue'
import SkuAnalysis from './SkuAnalysis.vue'
import SkuPlan from './SkuPlan.vue'

const product = ref(null)
const importId = ref(null)
const selected = ref(null)
const fileInput = ref(null)
const loading = ref('')
const switchingProduct = ref(false)
const error = ref('')
const stage = ref('material')
const stages = [
  { id: 'material', name: '规格与素材', note: '选择 SKU，核对原图' },
  { id: 'facts', name: '商品事实', note: '分析图片，追溯依据' },
  { id: 'plan', name: '套图规划', note: '安排构图与俄语文案' },
  { id: 'output', name: '成图与质检', note: '生成、返工与导出' },
]
/** 从首页或工作区唤起同一个原生文件选择器。 */
function chooseFile() {
  if (!loading.value) {
    fileInput.value.click()
  }
}

/**
 * 读取文件选择器中的采集文件，清空输入以支持重试。
 * @param {Event} event 文件选择事件
 */
function handleSelection(event) {
  const file = event.target.files[0]
  event.target.value = ''
  upload(file)
}

/**
 * 将文件或链接采集的 JSON 送入同一个导入接口，成功后才切换当前商品。
 * @param {File|string} source 本地采集文件或 1688 详情链接
 */
async function upload(source) {
  if (!source || loading.value) {
    return
  }
  loading.value = typeof source === 'string' ? 'link' : 'file'
  error.value = ''
  try {
    const file = loading.value === 'link' ? await collectOfferFile(source) : source
    const imported = await importProduct(file)
    importId.value = imported.importId
    product.value = imported.product
    selected.value = null
    stage.value = 'material'
    switchingProduct.value = false
  } catch (failure) {
    error.value = failure.message
  } finally {
    loading.value = ''
  }
}
</script>

<template>
  <input ref="fileInput" type="file" hidden accept=".json,.txt,application/json"
    aria-label="导入 1688 采集文件" :disabled="!!loading" @change="handleSelection">
  <ProductIntake v-if="!product" :loading="!!loading" :collecting="loading === 'link'" :stages="stages" :error="error"
    @choose="chooseFile" @file="upload" @collect="upload" />
  <section v-if="product" class="project">
    <div class="project-heading">
      <div>
        <p class="eyebrow">PRODUCT WORKSPACE</p>
        <h1>{{ product.productName }}</h1>
        <a v-if="product.sourceUrl" :href="product.sourceUrl" target="_blank" rel="noreferrer">查看 1688 商品页 ↗</a>
      </div>
      <button type="button" :disabled="!!loading" :aria-expanded="switchingProduct"
        @click="switchingProduct = !switchingProduct">导入其他商品</button>
    </div>
    <div v-if="switchingProduct" class="other-product">
      <OfferLinkForm :disabled="!!loading" :collecting="loading === 'link'" @collect="upload" />
      <button type="button" :disabled="!!loading" @click="chooseFile">
        {{ loading === 'file' ? '正在读取文件…' : '选择采集文件' }}
      </button>
    </div>
    <p v-if="error" role="alert">{{ error }}</p>
    <nav class="stage-nav" aria-label="商品制作阶段">
      <button v-for="(step, index) in stages" :key="step.id" type="button"
        :aria-current="stage === step.id ? 'step' : undefined" :disabled="!selected && index > 0"
        @click="stage = step.id">
        <span>{{ '0' + (index + 1) }}</span> {{ step.name }}
      </button>
    </nav>
    <p v-if="selected && stage !== 'material'" class="selected-context">
      当前规格 <b>{{ selected.name }}</b> <code>SKU {{ selected.skuId }}</code>
    </p>
    <div v-show="stage === 'material'" class="columns">
      <SkuPicker :key="importId" v-model="selected" :skus="product.skus" />
      <aside class="asset-preview panel" aria-live="polite">
        <h2>规格原图</h2>
        <template v-if="selected">
          <SkuImage :key="selected.skuId" :sku="selected" detail />
          <p>{{ selected.name }}<small>SKU {{ selected.skuId }}</small></p>
          <LocalSkuAsset :key="importId + ':' + selected.skuId" :import-id="importId" :sku-id="selected.skuId" />
          <SkuMaterialBundle :key="'bundle:' + importId + ':' + selected.skuId" :import-id="importId" :sku-id="selected.skuId" />
        </template>
        <p v-else class="empty-preview">选择一个规格，核对对应原图。</p>
      </aside>
    </div>
    <SkuAnalysis v-if="selected" v-show="stage === 'facts'"
      :key="'analysis:' + importId + ':' + selected.skuId" :import-id="importId" :sku-id="selected.skuId" />
    <SkuPlan v-if="selected" :stage="stage" :key="'plan:' + importId + ':' + selected.skuId"
      :import-id="importId" :sku-id="selected.skuId" @plan="stage = 'plan'" />
  </section>
</template>
