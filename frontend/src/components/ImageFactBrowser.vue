<script setup>
import { computed, nextTick, ref } from 'vue'
import BrowseNavigation from './BrowseNavigation.vue'

const props = defineProps({
  groups: { type: Array, required: true },
  statusLabels: { type: Object, required: true },
})
const selectedReference = ref(null)
const browser = ref(null)
const position = computed(currentPosition)
const group = computed(currentGroup)
const choices = computed(imageChoices)

/** 按素材 ID 找回正在查看的图片，新批次到达时维持当前位置。 */
function currentPosition() {
  const index = props.groups.findIndex(matchesSelection)
  return index < 0 ? 1 : index + 1
}

/** 判断这组观察是否来自用户当前浏览的素材。 */
function matchesSelection(item) {
  return item.reference === selectedReference.value
}

/** 获取当前图片的全部观察及其来源。 */
function currentGroup() {
  return props.groups[position.value - 1]
}

/** 生成图片跳转目录，保留采集字段对应的图型和原编号。 */
function imageChoices() {
  return props.groups.map(imageChoice)
}

/** 在已获得观察的图片中显示当前序号及素材名称。 */
function imageChoice(item, index) {
  return `${index + 1} / ${props.groups.length} · ${item.title}`
}

/**
 * 保存所选素材，使用吸顶导航换图时从新图第一条观察开始阅读。
 * @param {number} nextPosition 用户选择的图片序号，从一开始
 */
async function selectImage(nextPosition) {
  const readingBelowHeader = browser.value.getBoundingClientRect().top < 0
  selectedReference.value = props.groups[nextPosition - 1].reference
  if (readingBelowHeader) {
    await nextTick()
    browser.value?.scrollIntoView({ block: 'start' })
  }
}
</script>

<template>
  <div v-if="group" ref="browser" class="image-browser">
    <BrowseNavigation v-if="groups.length > 1" label="图片观察导航" unit="张"
      :choices="choices" :position="position" @navigate="selectImage" />
    <section class="image-group">
      <a class="image-preview" :href="group.url" target="_blank" rel="noreferrer"
        :aria-label="'查看' + group.title + '原图'">
        <img :src="group.url" :alt="group.title" decoding="async">
        <span>查看原图 ↗</span>
      </a>
      <div class="observation-body">
        <header class="image-header" aria-live="polite">
          <h4>{{ group.title }}</h4>
          <span class="observation-count">{{ group.observations.length }} 条观察</span>
          <span v-if="group.reused === true" class="origin reused">复用结果</span>
          <span v-else-if="group.reused === false" class="origin fresh">本轮识别</span>
          <span v-if="group.referenceOnlyCount" class="observation-count"
            title="这些观察描述图中的对象，尚无依据把它们用于当前规格的套图。">
            {{ group.referenceOnlyCount === group.observations.length ? '仅供参考' : '部分观察仅供参考' }}
          </span>
        </header>
        <dl class="image-observations">
          <div v-for="{ fact, evidence, referenceOnly, reason } in group.observations" :key="fact.id" class="fact">
            <dt>
              {{ fact.attribute }}
              <span class="fact-status" :data-status="fact.status">{{ statusLabels[fact.status] }}</span>
              <span v-if="referenceOnly && group.referenceOnlyCount !== group.observations.length">仅供参考</span>
            </dt>
            <dd>
              <p v-if="fact.value">{{ fact.value }} {{ fact.unit }}</p>
              <p v-if="reason">{{ reason }}</p>
              <ul>
                <li v-for="(source, index) in evidence" :key="index">
                  {{ source.position }} · {{ source.excerpt }}
                </li>
              </ul>
            </dd>
          </div>
        </dl>
      </div>
    </section>
  </div>
</template>

<style scoped>
.image-browser {
  scroll-margin-top: 4rem;
}

.image-browser :deep(.browse-navigation) {
  position: sticky;
  top: 4rem;
  z-index: 1;
  background: var(--surface);
  border-radius: 6px;
  box-shadow: 0 0 0 3px var(--surface);
}

.image-group {
  display: grid;
  grid-template-columns: clamp(100px, 17vw, 200px) minmax(0, 1fr);
  align-items: start;
  gap: clamp(14px, 2vw, 28px);
}

.image-preview {
  display: block;
  text-align: center;
}

.image-preview img {
  width: 100%;
  height: clamp(100px, 18vw, 220px);
  margin-bottom: 7px;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: var(--surface);
  object-fit: contain;
}

.image-header {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 10px;
}

.observation-count, .origin {
  font-size: 13px;
}

.origin {
  padding: 2px 7px;
  border-radius: 4px;
}

.reused {
  color: #34562d;
  background: #dfedd4;
}

.fresh {
  color: #284e86;
  background: #e7eefb;
}

.image-observations {
  margin: 12px 0 0;
}

.fact {
  padding-block: 10px;
  border-top: 1px solid var(--line);
}

dt {
  font-weight: 600;
}

dd {
  margin: 0;
}

dd ul {
  padding-inline-start: 20px;
}

@media (max-width: 600px) {
  .image-group {
    grid-template-columns: minmax(0, 1fr);
  }

  .image-preview {
    display: flex;
    align-items: center;
    gap: 12px;
  }

  .image-preview img {
    width: 68px;
    height: 68px;
    margin: 0;
  }
}
</style>
