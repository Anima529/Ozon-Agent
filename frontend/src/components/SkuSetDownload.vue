<script setup>
import { computed, ref } from 'vue'
import { downloadImageSet } from '../api/generation.js'

const props = defineProps({
  skuPath: { type: String, required: true },
  version: { type: String, required: true },
  images: { type: Array, required: true },
  statuses: { type: Object, required: true },
  typeLabels: { type: Map, required: true },
})

const emit = defineEmits(['refresh'])
const pending = ref(false)
const error = ref('')
const availability = computed(checkAvailability)

/**
 * 使用后端提供的可下载版本和质检状态，列出本次导出的缺图及待处理项。
 *
 * @returns {{missing: string[], warnings: string[]}} 当前按钮旁显示的缺图和提示
 */
function checkAvailability() {
  const missing = []
  const warnings = []
  for (const [index, image] of props.images.entries()) {
    const type = props.typeLabels.get(image.type) ?? image.type
    const label = `第 ${index + 1} 张${type}`
    const status = props.statuses[image.imageId]
    if (!status?.artifactRevision) {
      missing.push(label)
      continue
    }
    if (status.review?.status !== 'PASSED' || status.artifactRevision !== status.attemptId) {
      warnings.push(label)
    }
  }
  return { missing, warnings }
}

/** 下载当前已就绪的套图；如果服务器发现状态变化，刷新状态并保留明确的报错。 */
async function downloadArchive() {
  if (pending.value || availability.value.missing.length || !props.images.length) {
    return
  }
  pending.value = true
  error.value = ''
  try {
    const { file, fileName } = await downloadImageSet(props.skuPath, props.version, availability.value.warnings.length > 0)
    const address = URL.createObjectURL(file)
    const link = document.createElement('a')
    link.href = address
    link.download = fileName
    link.click()

    /** 浏览器接收下载后释放压缩包的临时地址。 */
    function releaseArchiveUrl() {
      URL.revokeObjectURL(address)
    }

    window.setTimeout(releaseArchiveUrl, 1000)
  } catch (failure) {
    error.value = failure.message
    emit('refresh')
  } finally {
    pending.value = false
  }
}
</script>

<template>
  <section class="set-download" aria-label="整套下载">
    <p v-if="availability.missing.length" role="status">
      尚缺可下载成图 · {{ availability.missing.join('、') }}
    </p>
    <p v-else-if="availability.warnings.length" role="status">
      含待处理项 · {{ availability.warnings.join('、') }}。下载包会附上当前版本及质检记录。
    </p>
    <button type="button" :disabled="pending || !images.length || Boolean(availability.missing.length)" @click="downloadArchive">
      {{ pending ? '正在打包…' : availability.warnings.length ? '下载整套（含待处理项）' : '下载整套 ZIP' }}
    </button>
    <p v-if="error" role="alert">{{ error }}</p>
  </section>
</template>

<style scoped>
.set-download {
  margin-block: 0.8rem;
}

.set-download p {
  margin-block: 0.4rem;
}
</style>
