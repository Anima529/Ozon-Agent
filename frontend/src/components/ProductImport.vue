<script setup>
import { ref } from 'vue'
import { importProduct } from '../api/imports.js'
import SkuImage from './SkuImage.vue'
import LocalSkuAsset from './LocalSkuAsset.vue'
import SkuMaterialBundle from './SkuMaterialBundle.vue'
import SkuAnalysis from './SkuAnalysis.vue'
import SkuPlan from './SkuPlan.vue'

const product = ref(null)
const importId = ref(null)
const selected = ref(null)
const loading = ref(false)
const error = ref('')

/** 导入新商品时清除旧选款，并允许失败后再次选择同一文件。 */
async function upload(event) {
  const input = event.target
  const file = input.files[0]
  if (!file) {
    return
  }

  loading.value = true
  error.value = ''
  selected.value = null
  product.value = null
  importId.value = null
  try {
    const imported = await importProduct(file)
    importId.value = imported.importId
    product.value = imported.product
  } catch (failure) {
    error.value = failure.message
  } finally {
    loading.value = false
    input.value = ''
  }
}
</script>

<template>
  <section class="upload">
    <label>导入 1688 采集文件
      <input
        type="file"
        accept=".json,.txt,application/json"
        :disabled="loading"
        @change="upload"
      >
    </label>
    <p v-if="loading" role="status">正在读取商品…</p>
    <p v-if="error" role="alert">{{ error }}</p>
  </section>
  <section v-if="product">
    <h2>{{ product.productName }}</h2>
    <a
      v-if="product.sourceUrl"
      :href="product.sourceUrl"
      target="_blank"
      rel="noreferrer"
    >
      查看 1688 商品页 ↗
    </a>
    <div class="columns">
      <fieldset>
        <legend>选择规格 · {{ product.skus.length }} 款</legend>
        <label v-for="sku in product.skus" :key="sku.skuId" class="option">
          <input
            v-model="selected"
            type="radio"
            name="sku"
            :value="sku"
          >
          <span class="thumb">
            <SkuImage :sku="sku" />
          </span>
          <span>
            {{ sku.name }}
            <small>{{ sku.skuId }}</small>
          </span>
        </label>
      </fieldset>
      <aside aria-live="polite">
        <h3>规格原图</h3>
        <template v-if="selected">
          <SkuImage :key="selected.skuId" :sku="selected" detail />
          <p>
            {{ selected.name }}
            <small>SKU {{ selected.skuId }}</small>
          </p>
          <LocalSkuAsset
            :key="importId + ':' + selected.skuId"
            :import-id="importId"
            :sku-id="selected.skuId"
          />
          <SkuMaterialBundle
            :key="'bundle:' + importId + ':' + selected.skuId"
            :import-id="importId"
            :sku-id="selected.skuId"
          />
        </template>
        <p v-else>选择一个规格，核对对应原图。</p>
      </aside>
    </div>
    <SkuAnalysis
      v-if="selected"
      :key="'analysis:' + importId + ':' + selected.skuId"
      :import-id="importId"
      :sku-id="selected.skuId"
    />
    <SkuPlan
      v-if="selected"
      :key="'plan:' + importId + ':' + selected.skuId"
      :import-id="importId"
      :sku-id="selected.skuId"
    />
  </section>
</template>

<style scoped>
.upload, aside {
  background: #f3f6f6;
  padding: 1.25rem;
  border-radius: .75rem;
}

.upload input, small {
  display: block;
  margin-top: .45rem;
}

small {
  color: #526675;
}

.columns {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 1.25rem;
  margin-top: 1.5rem;
  align-items: start;
}

fieldset {
  min-width: 0;
  border: 1px solid #d1dbdc;
  border-radius: .75rem;
}

.option {
  display: flex;
  align-items: center;
  padding: .5rem;
  gap: .6rem;
  cursor: pointer;
}

.option:has(:checked) {
  background: #e4f2ed;
}

.thumb {
  width: 3.5rem;
  flex: none;
  font-size: .75rem;
}

.thumb :deep(img) {
  width: 100%;
  height: 3.5rem;
  object-fit: contain;
}

aside {
  position: sticky;
  top: 1rem;
}

aside :deep(img) {
  display: block;
  max-width: 100%;
  max-height: 22rem;
  object-fit: contain;
}

a {
  color: #176054;
}

@media (max-width: 650px) {
  .columns {
    grid-template-columns: 1fr;
  }

  aside {
    grid-row: 1;
    position: static;
  }
}
</style>
