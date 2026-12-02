<script setup>
import { ref } from 'vue'
import OfferLinkForm from './OfferLinkForm.vue'

defineProps({
  loading: Boolean,
  collecting: Boolean,
  error: String,
  stages: { type: Array, required: true },
})
const emit = defineEmits(['choose', 'file', 'collect'])
const dragging = ref(false)

/**
 * 接收拖入的采集文件，交给工作台的统一导入入口。
 * @param {DragEvent} event 包含本地文件的拖放事件
 */
function handleDrop(event) {
  dragging.value = false
  emit('file', event.dataTransfer.files[0])
}
</script>

<template>
  <section class="studio-cover" aria-labelledby="intake-title">
    <div class="cover-copy">
      <p class="cover-kicker"><i aria-hidden="true"></i> PRODUCT IMAGE STUDIO</p>
      <h1 id="intake-title">商品套图<span>创作工作台<span class="title-period" aria-hidden="true">.</span></span></h1>
      <p class="cover-description">导入 1688 商品资料，选择一个 SKU，<br>开始制作 Ozon 俄语商品套图。</p>
      <OfferLinkForm :disabled="loading" :collecting="collecting" @collect="emit('collect', $event)" />
      <p v-if="error" role="alert">{{ error }}</p>
    </div>
    <button type="button" class="intake-tray" :class="{ dragging }" :disabled="loading"
      @click="emit('choose')" @dragover.prevent="dragging = true" @dragleave="dragging = false"
      @drop.prevent="handleDrop">
      <span class="tray-rim" aria-hidden="true"></span>
      <span class="folder" aria-hidden="true">
        <span class="folder-tab"></span>
        <span class="file-sheet"><i>{ }</i></span>
        <span class="folder-face"><i>↑</i></span>
      </span>
      <span class="tray-label">
        <strong>{{ loading && !collecting ? '正在读取文件…' : dragging ? '松开以导入文件' : '选择或拖入采集文件' }}</strong>
        <small>JSON <i>/</i> TXT</small>
      </span>
    </button>
  </section>
  <section class="workflow" aria-label="制作流程">
    <div class="workflow-heading">
      <p class="eyebrow">WORKFLOW</p>
      <h2>制作流程</h2>
    </div>
    <ol>
      <li v-for="step in stages" :key="step.id"><b>{{ step.name }}</b><span>{{ step.note }}</span></li>
    </ol>
  </section>
</template>
