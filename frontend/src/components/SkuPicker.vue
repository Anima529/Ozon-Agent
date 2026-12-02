<script setup>
import { computed, ref, watch } from 'vue'
import BrowseNavigation from './BrowseNavigation.vue'
import SkuImage from './SkuImage.vue'

const props = defineProps({
  skus: { type: Array, required: true },
})
const selected = defineModel({ type: Object, default: null })
const pageSize = 6
const search = ref('')
const page = ref(1)
const matches = computed(filterSkus)
const choices = computed(pageChoices)
const pageSkus = computed(currentPageSkus)

/** 按名称或编号搜索全部规格，然后对命中结果分页。 */
function filterSkus() {
  const query = search.value.trim().toLowerCase()
  if (!query) {
    return props.skus
  }
  const found = []
  for (const sku of props.skus) {
    if (sku.name.toLowerCase().includes(query) || String(sku.skuId).includes(query)) {
      found.push(sku)
    }
  }
  return found
}

/** 在跳页目录中显示每页匹配规格的序号范围，包括最后的不足一页。 */
function pageChoices() {
  const labels = []
  for (let start = 0; start < matches.value.length; start += pageSize) {
    const end = Math.min(start + pageSize, matches.value.length)
    labels.push(`第 ${labels.length + 1} 页 · ${start + 1}–${end}`)
  }
  return labels
}

/** 获取当前页的规格，翻页时保留已经选定的 SKU。 */
function currentPageSkus() {
  const start = (page.value - 1) * pageSize
  return matches.value.slice(start, start + pageSize)
}

/** 搜索条件变化后从第一条匹配结果开始浏览。 */
function resetPage() {
  page.value = 1
}

watch(search, resetPage)
</script>

<template>
  <fieldset class="sku-picker panel">
    <legend>选择规格 · {{ skus.length }} 款</legend>
    <input v-model="search" type="search" aria-label="搜索规格名称或 SKU" placeholder="搜索规格名称或 SKU">
    <p v-if="search.trim()" role="status" class="match-count">匹配 {{ matches.length }} 款</p>
    <BrowseNavigation v-if="choices.length > 1" label="规格分页" unit="页"
      :choices="choices" :position="page" @navigate="page = $event" />
    <div class="sku-options">
      <label v-for="sku in pageSkus" :key="sku.skuId" class="option">
        <input v-model="selected" type="radio" name="sku" :value="sku">
        <span class="thumb"><SkuImage :sku="sku" /></span>
        <span>{{ sku.name }}<small>{{ sku.skuId }}</small></span>
      </label>
      <p v-if="!matches.length" class="empty-note">没有匹配的规格</p>
    </div>
  </fieldset>
</template>

<style scoped>
.match-count {
  margin-block: 8px;
  color: var(--muted);
  font-size: 13px;
}
</style>
