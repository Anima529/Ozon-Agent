<script setup>
import { ref } from 'vue'
import { prepareSkuAsset } from '../api/imports.js'

const props = defineProps({
  importId: { type: String, required: true },
  skuId: { type: String, required: true },
})
const asset = ref(null)
const busy = ref(false)
const error = ref('')

/** 从当前组件绑定的导入快照准备原图；切换 SKU 时由父级创建新组件。 */
async function prepare() {
  busy.value = true
  error.value = ''
  try {
    asset.value = await prepareSkuAsset(props.importId, props.skuId)
  } catch (failure) {
    error.value = failure.message
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <section>
    <button v-if="!asset" type="button" :disabled="busy" @click="prepare">
      {{ busy ? '正在保存原图…' : '保存规格原图到本地' }}
    </button>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="asset">
      <p role="status">原图已保存 · {{ asset.width }} × {{ asset.height }} 像素</p>
      <p>采集字段 <code>{{ asset.sourceField }}</code></p>
      <a :href="asset.previewUrl" target="_blank" rel="noreferrer">查看已保存的原图 ↗</a>
    </template>
  </section>
</template>
