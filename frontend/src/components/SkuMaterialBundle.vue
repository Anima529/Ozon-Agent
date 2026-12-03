<script setup>
import { computed, onMounted, ref } from 'vue'
import { requestMaterialBundle } from '../api/imports.js'

const props = defineProps({
  importId: {
    type: String,
    required: true,
  },
  skuId: {
    type: String,
    required: true,
  },
})

const emit = defineEmits(['ready'])
const result = ref(null)
const loading = ref(true)
const preparing = ref(false)
const error = ref('')
const bundle = computed(getBundle)
const failureCount = computed(countFailures)

/** 取当前组件所绑定 SKU 的素材清单。 */
function getBundle() {
  return result.value?.bundle
}

/** 统计缺少本地文件的项，供工作台决定是否显示重试按钮。 */
function countFailures() {
  if (!bundle.value) {
    return 0
  }
  let count = bundle.value.original.asset ? 0 : 1
  for (const item of bundle.value.candidates) {
    if (!item.asset) {
      count++
    }
  }
  return count
}

/** 切换到已有素材包的规格时，恢复上次保存的清单。 */
async function loadBundle() {
  try {
    result.value = await requestMaterialBundle(props.importId, props.skuId, false)
    emit('ready', Boolean(bundle.value) && failureCount.value === 0)
  } catch (failure) {
    error.value = failure.message
  } finally {
    loading.value = false
  }
}

/** 下载尚未保存的图片。重试期间继续显示上一次提交的清单。 */
async function prepareBundle() {
  preparing.value = true
  error.value = ''
  try {
    result.value = await requestMaterialBundle(props.importId, props.skuId, true)
    emit('ready', Boolean(bundle.value) && failureCount.value === 0)
  } catch (failure) {
    error.value = failure.message
  } finally {
    preparing.value = false
  }
}

onMounted(loadBundle)
</script>

<template>
  <section class="material-bundle">
    <h3>SKU 素材包</h3>
    <p v-if="loading" role="status">正在读取本地素材清单…</p>
    <p v-if="preparing" role="status">正在下载并核验图片，请稍候。</p>
    <button
      v-if="!loading && (!bundle || failureCount)"
      type="button"
      :disabled="preparing"
      @click="prepareBundle"
    >
      {{ bundle ? '重试未获取的图片' : '准备 SKU 素材包' }}
    </button>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="bundle">
      <p v-if="failureCount" role="status">有 {{ failureCount }} 张图片待获取。</p>
      <p v-if="bundle.original.asset">
        <a :href="result.originalUrl" target="_blank" rel="noreferrer">查看已保存的规格原图</a>
        <small>{{ bundle.original.asset.width }} × {{ bundle.original.asset.height }} 像素</small>
        <code>{{ bundle.original.source.field }}</code>
      </p>
      <p v-else>规格原图 · {{ bundle.original.error }}</p>
      <details v-if="bundle.candidates.length">
        <summary>商品图与详情图 · {{ bundle.candidates.length }} 张待核对</summary>
        <ul>
          <li v-for="item in bundle.candidates" :key="item.id">
            <code>{{ item.source.field }}</code>
            <template v-if="item.asset">
              <a :href="result.candidateBaseUrl + '/' + item.id" target="_blank" rel="noreferrer">
                查看图片 · {{ item.asset.width }} × {{ item.asset.height }}
              </a>
            </template>
            <span v-else>{{ item.error }}</span>
          </li>
        </ul>
      </details>
      <p v-else>采集文件中没有额外的候选商品图或详情图。</p>
    </template>
  </section>
</template>

<style scoped>
.material-bundle {
  margin-top: 1.25rem;
  padding-top: 0.75rem;
  border-top: 1px solid #d1dbdc;
}

ul {
  max-height: 13rem;
  overflow-y: auto;
  padding-left: 1.25rem;
}

li {
  margin-bottom: 0.5rem;
}

a, small, code {
  display: block;
}
</style>
