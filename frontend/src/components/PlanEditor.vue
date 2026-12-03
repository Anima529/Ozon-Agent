<script setup>
import { ref } from 'vue'

const props = defineProps({
  image: { type: Object, required: true },
  typeLabels: { type: Map, required: true },
  state: { type: Object, required: true },
  busy: { type: Boolean, required: true },
})
const emit = defineEmits(['save', 'cancel'])
const row = ref({
  type: props.image.type,
  objective: props.image.objective,
  composition: props.image.composition,
  covers: [...(props.image.covers ?? [])],
  materialId: props.image.materialId,
  copy: (props.image.copy ?? []).map(copyCaption),
})
const typeOptions = collectTypeOptions()

/**
 * 合并标准图型与本套规划已有的自定义名称，让旧计划也能回显并再次选用。
 * @returns {Map<string, string>} 接口原值和对应的显示名称
 */
function collectTypeOptions() {
  const options = new Map(props.typeLabels)
  let customCount = 0
  for (const image of props.state.plan.images) {
    for (const value of [image.type, ...(image.covers ?? [])]) {
      if (!options.has(value)) {
        const knownLabel = props.typeLabels.get(value.toUpperCase())
        if (knownLabel) {
          options.set(value, knownLabel)
        } else if (/\p{Script=Han}/u.test(value) && !/[a-z]/i.test(value)) {
          options.set(value, value)
        } else {
          customCount++
          options.set(value, `自定义图型 ${customCount}`)
        }
      }
    }
  }
  return options
}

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
  emit('save', {
    type: row.value.type,
    objective: row.value.objective,
    composition: row.value.composition,
    materialId: row.value.materialId,
    covers: [...row.value.covers],
    copy,
  })
}
</script>

<template>
  <form class="plan-editor" @submit.prevent="submit">
    <fieldset :disabled="busy">
      <label>图型
        <select v-model="row.type" required>
          <option v-for="[value, label] in typeOptions" :key="value" :value="value">{{ label }}</option>
        </select>
      </label>
      <fieldset class="coverage-options">
        <legend>兼顾目标（可多选）</legend>
        <label v-for="[value, label] in typeOptions" :key="value">
          <input v-model="row.covers" type="checkbox" :value="value">
          {{ label }}
        </label>
      </fieldset>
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
textarea, select {
  box-sizing: border-box;
  width: 100%;
  padding: .55rem;
  color: inherit;
  font: inherit;
  border: 1px solid #aab8a6;
  border-radius: .35rem;
  background: white;
}
.plan-editor .coverage-options {
  display: flex;
  flex-wrap: wrap;
  gap: .4rem 1rem;
}
.coverage-options label {
  display: inline-flex;
  align-items: center;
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
