<script setup>
import { computed, ref, toRef, watch } from 'vue'

const props = defineProps({
  sku: {
    type: Object,
    required: true,
  },
  detail: Boolean,
})
const failed = ref(false)
const useFallback = ref(false)

/** 列表优先加载缩略图，详情优先加载同款原图。 */
function previewUrl() {
  if (!props.detail || useFallback.value) {
    return props.sku.thumbnailUrl || props.sku.imageUrl
  }
  return props.sku.imageUrl
}

const source = computed(previewUrl)

/** 切换规格时重新尝试加载对应原图。 */
function resetPreview() {
  failed.value = false
  useFallback.value = false
}

/** 原图无法读取时，让预览区显示失败提示。 */
function markPreviewFailed() {
  if (props.detail && props.sku.thumbnailUrl && !useFallback.value) {
    useFallback.value = true
    return
  }
  failed.value = true
}

watch(toRef(props, 'sku'), resetPreview)
</script>

<template>
  <img
    v-if="source && !failed"
    :key="source"
    :src="source"
    :loading="detail ? 'eager' : 'lazy'"
    :alt="sku.name"
    referrerpolicy="no-referrer"
    @error="markPreviewFailed"
  >
  <span v-else>{{ sku.imageUrl ? '预览失败' : '缺少规格图' }}</span>
  <p v-if="detail && useFallback && !failed">原图加载失败，当前显示采集缩略图。</p>
  <a v-if="detail && source" :href="source" target="_blank" rel="noreferrer">
    {{ useFallback ? '打开采集缩略图' : '打开原图' }} ↗
  </a>
</template>
