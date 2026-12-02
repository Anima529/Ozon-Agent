<script setup>
import OfferLinkForm from './OfferLinkForm.vue'

defineProps({
  collecting: Boolean,
  error: String,
  stages: { type: Array, required: true },
})
const emit = defineEmits(['collect'])
</script>

<template>
  <section class="studio-cover" aria-labelledby="intake-title">
    <header class="cover-copy">
      <h1 id="intake-title"><span>商品套图</span><span>创作工作台<span class="title-period" aria-hidden="true">.</span></span></h1>
      <p class="cover-description">导入 1688 商品，选择 SKU，制作 Ozon 俄语商品套图。</p>
    </header>
    <div class="cover-import">
      <OfferLinkForm class="cover-link-form" :collecting="collecting" @collect="emit('collect', $event)" />
      <p v-if="error" role="alert">{{ error }}</p>
    </div>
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
