<script setup>
import { computed, onMounted, ref } from 'vue'
import { requestImagePlan } from '../api/planning.js'
import SkuGeneration from './SkuGeneration.vue'

const props = defineProps({
  stage: {
    type: String,
    required: true,
  },
  importId: {
    type: String,
    required: true,
  },
  skuId: {
    type: String,
    required: true,
  },
})

const result = ref(null)
defineEmits(['plan'])
const pending = ref(null)
const error = ref('')
const generationKey = ref(0)
const factsById = computed(indexReferencedFacts)
const imageTypeLabels = new Map(Object.entries({
  MAIN: '主图',
  DETAIL: '细节图',
  SELLING_POINT: '卖点图',
  FUNCTION: '功能图',
  DIMENSION: '尺寸图',
  SCENE: '场景图',
}))

/**
 * 建立当前计划内引用的事实索引，使用规划时保存的来源快照。
 *
 * @returns {Map<string, object>} 按事实 ID 查找原始证据
 */
function indexReferencedFacts() {
  const facts = new Map()
  for (const fact of result.value?.plan.facts ?? []) {
    facts.set(fact.id, fact)
  }
  return facts
}

/**
 * 读取或生成当前规格计划。生成失败时保留上次成功结果。
 *
 * @param {'read'|'create'} action 本次执行的操作
 */
async function loadPlan(action) {
  if (pending.value) {
    return
  }
  pending.value = action
  error.value = ''
  try {
    result.value = await requestImagePlan(props.importId, props.skuId, action)
    generationKey.value += 1
  } catch (failure) {
    error.value = failure.message
  } finally {
    pending.value = null
  }
}

/** 页面进入选定规格时恢复已保存计划。 */
function restorePlan() {
  return loadPlan('read')
}

/**
 * 生成当前素材包的图片证据地址。
 *
 * @param {string} materialId 计划或证据引用的图片 ID
 * @returns {string} 对应的本地图片接口
 */
function materialUrl(materialId) {
  if (materialId === 'sku') {
    return `${result.value.skuPath}/asset`
  }
  return `${result.value.skuPath}/material-bundle/${encodeURIComponent(materialId)}`
}

/**
 * 将一张组合图兼顾的表达目标显示为工作台图型名称。
 *
 * @param {string[]} goals 后端返回的兼顾目标
 * @returns {string} 可直接显示的图型名称列表
 */
function coverageLabels(goals) {
  const labels = []
  for (const type of goals) {
    labels.push(imageTypeLabels.get(type) ?? type)
  }
  return labels.join('、')
}

onMounted(restorePlan)
</script>

<template>
  <section v-show="stage === 'plan'" class="planning work-panel">
    <h3>套图规划</h3>
    <p>准备 SKU 素材包并提取商品事实后，即可规划每张图的俄语文案和素材。</p>
    <button type="button" :disabled="Boolean(pending)" @click="loadPlan('create')">
      {{ result ? '重新生成套图计划' : '生成套图计划' }}
    </button>
    <p v-if="pending" role="status">
      {{ pending === 'create' ? '正在生成并核对套图计划…' : '正在读取套图计划…' }}
    </p>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="result">
      <p>{{ result.plan.reasoningModel }} · 已规划 {{ result.plan.images.length }} 张</p>
      <div class="plan-grid">
        <article v-for="(image, index) in result.plan.images" :key="image.imageId" class="planned-image">
          <div class="plan-card-title">
            <span aria-hidden="true">{{ String(index + 1).padStart(2, '0') }}</span>
            <h4>{{ imageTypeLabels.get(image.type) ?? image.type }}</h4>
          </div>
          <p v-if="image.covers?.length">
            同时覆盖 {{ coverageLabels(image.covers) }}
          </p>
          <p>{{ image.objective }}</p>
          <p>{{ image.composition }}</p>
          <p>
            <a :href="materialUrl(image.materialId)" target="_blank" rel="noreferrer">
              {{ image.materialId === 'sku' ? '查看规格原图' : '查看素材 ' + image.materialId }}
            </a>
          </p>
          <ul class="captions">
            <li v-for="(caption, index) in image.copy" :key="index">
              <strong v-if="caption.text" lang="ru">{{ caption.text }}</strong>
              <details v-if="factsById.has(caption.factId)">
                <summary>
                  来源 · {{ factsById.get(caption.factId).attribute }}
                  <span v-if="factsById.get(caption.factId).status === 'OBSERVED'"> · 模型识别</span>
                </summary>
                <ul>
                  <li v-for="(source, sourceIndex) in factsById.get(caption.factId).evidence" :key="sourceIndex">
                    <a v-if="source.position" :href="materialUrl(source.reference)" target="_blank" rel="noreferrer">
                      {{ source.reference }} · {{ source.position }}
                    </a>
                    <code v-else>{{ source.reference }}</code>
                    <span> · {{ source.excerpt }}</span>
                  </li>
                </ul>
              </details>
            </li>
          </ul>
        </article>
      </div>
      <section v-if="result.plan.omissions.length" class="omissions">
        <h4>省略的图型</h4>
        <ul>
          <li v-for="entry in result.plan.omissions" :key="entry.type">
            <strong>{{ imageTypeLabels.get(entry.type) ?? entry.type }}</strong> · {{ entry.reason }}
          </li>
        </ul>
      </section>
    </template>
  </section>
  <SkuGeneration v-if="result" v-show="stage === 'output'" :key="generationKey" :sku-path="result.skuPath" :images="result.plan.images" />
  <section v-else-if="stage === 'output'" class="work-panel">
    <h3>套图生成</h3>
    <p v-if="pending" role="status">正在读取套图计划…</p>
    <p v-else>生成套图计划后，可在这里查看成图与质检结果。</p>
    <button type="button" @click="$emit('plan')">前往套图规划 →</button>
  </section>
</template>

<style scoped>
.planning {
  margin-top: 1.75rem;
  border-top: 1px solid #d1dbdc;
}

.planned-image {
  margin: 1rem 0;
  padding: 0.85rem 1rem;
  border: 1px solid #d1dbdc;
  border-radius: 0.5rem;
  overflow-wrap: anywhere;
}

.planned-image h4 {
  margin: 0;
}

.planned-image p {
  margin: 0.55rem 0;
}

.captions {
  padding-left: 1.25rem;
}

.captions > li + li {
  margin-top: 0.6rem;
}

summary {
  padding-top: 0.25rem;
  color: #31546a;
  cursor: pointer;
}

.omissions {
  margin-bottom: 1.75rem;
}
</style>
