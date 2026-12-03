<script setup>
import { ref } from 'vue'

const props = defineProps({
  image: { type: Object, required: true },
  state: { type: Object, required: true },
  busy: { type: Boolean, required: true },
})
const emit = defineEmits(['save', 'cancel'])
const row = ref({
  type: props.image.type,
  objective: props.image.objective,
  composition: props.image.composition,
  covers: (props.image.covers ?? []).join('、'),
  materialId: props.image.materialId,
  copy: (props.image.copy ?? []).map(copyCaption),
})

/**
 * 复制本图文案与来源，取消时直接丢弃表单中的副本。
 * @param {object} caption 已保存的文案
 * @returns {object} 可编辑的文案
 */
function copyCaption(caption) {
  return {
    key: crypto.randomUUID(),
    factId: caption.factId,
    text: caption.text ?? '',
    sellingPoint: caption.sellingPoint ?? '',
  }
}

/** 提交当前图卡的字段和事实引用。 */
function submit() {
  const copy = []
  for (const caption of row.value.copy) {
    copy.push({
      factId: caption.factId,
      text: caption.text,
      sellingPoint: caption.sellingPoint.trim() || null,
    })
  }
  const covers = []
  for (const goal of row.value.covers.split('、')) {
    if (goal.trim()) {
      covers.push(goal.trim())
    }
  }
  emit('save', {
    type: row.value.type,
    objective: row.value.objective,
    composition: row.value.composition,
    materialId: row.value.materialId,
    covers,
    copy,
  })
}
</script>

<template>
  <form class="plan-editor" @submit.prevent="submit">
    <fieldset :disabled="busy">
      <label>图型<input v-model="row.type" required /></label>
      <label>兼顾目标（以顿号分隔）<input v-model="row.covers" /></label>
      <label>表达目标<textarea v-model="row.objective" required rows="2"></textarea></label>
      <label>构图与排版<textarea v-model="row.composition" required rows="3"></textarea></label>
      <label>参考素材
        <select v-model="row.materialId" required>
          <option v-for="id in state.materialIds" :key="id" :value="id">{{ id === 'sku' ? '规格原图' : id }}</option>
        </select>
      </label>
      <div v-for="(caption, position) in row.copy" :key="caption.key" class="caption-edit">
        <label>第 {{ position + 1 }} 条事实来源
          <select v-model="caption.factId" required>
            <option v-for="fact in state.availableFacts" :key="fact.id" :value="fact.id">
              {{ fact.id }} · {{ fact.attribute }} · {{ fact.value?.slice(0, 90) }} {{ fact.unit }}
            </option>
          </select>
        </label>
        <label>购买理由（中文，可选）<textarea v-model="caption.sellingPoint" rows="2"></textarea></label>
        <label>俄语文案（留空仅引用画面依据）<textarea v-model="caption.text" lang="ru" rows="2"></textarea></label>
        <button type="button" @click="row.copy.splice(position, 1)">移除此条</button>
      </div>
      <button type="button" :disabled="!state.availableFacts.length"
        @click="row.copy.push(copyCaption({ factId: state.availableFacts[0].id, text: '' }))">添加卖点、文案或依据</button>
      <div class="actions footer-actions">
        <button type="submit">保存修改</button>
        <button type="button" @click="emit('cancel')">取消</button>
      </div>
    </fieldset>
  </form>
</template>

<style scoped>
.plan-editor fieldset {
  min-width: 0;
  border: 0;
  padding: 0;
  display: grid;
  gap: .8rem;
}
.actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: .5rem;
}
label, .caption-edit {
  display: grid;
  gap: .35rem;
  min-width: 0;
}
input, textarea, select {
  box-sizing: border-box;
  width: 100%;
  padding: .55rem;
  color: inherit;
  font: inherit;
  border: 1px solid #aab8a6;
  border-radius: .35rem;
  background: white;
}
textarea {
  resize: vertical;
}
button {
  justify-self: start;
}
.footer-actions {
  margin-top: 1rem;
}
</style>
