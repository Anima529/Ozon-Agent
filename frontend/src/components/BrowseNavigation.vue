<script setup>
defineProps({
  label: { type: String, required: true },
  unit: { type: String, required: true },
  choices: { type: Array, required: true },
  position: { type: Number, required: true },
})

defineEmits(['navigate'])
</script>

<template>
  <nav class="browse-navigation" :aria-label="label">
    <button type="button" :disabled="position === 1" @click="$emit('navigate', 1)">
      首{{ unit }}
    </button>
    <button type="button" :aria-label="'上一' + unit" :disabled="position === 1"
      @click="$emit('navigate', position - 1)">‹</button>
    <select :aria-label="label + '快速跳转'" :value="position"
      @change="$emit('navigate', Number($event.target.value))">
      <option v-for="(choice, index) in choices" :key="choice" :value="index + 1">
        {{ choice }}
      </option>
    </select>
    <button type="button" :aria-label="'下一' + unit" :disabled="position === choices.length"
      @click="$emit('navigate', position + 1)">›</button>
    <button type="button" :disabled="position === choices.length" @click="$emit('navigate', choices.length)">
      末{{ unit }}
    </button>
  </nav>
</template>

<style scoped>
.browse-navigation {
  display: grid;
  grid-template-columns: auto auto minmax(0, 1fr) auto auto;
  align-items: stretch;
  max-width: 34rem;
  gap: 4px;
  margin-block: 12px;
}

.browse-navigation button,
.browse-navigation select {
  min-width: 0;
  min-height: 38px;
  padding: 4px 9px;
  border: 1px solid var(--line);
  border-radius: 6px;
  color: var(--ink);
  background: var(--surface);
  font: inherit;
  font-size: 13px;
}

.browse-navigation select {
  background: #f4f6ef;
  cursor: pointer;
}

.browse-navigation button[aria-label] {
  min-width: 32px;
  font-size: 19px;
  line-height: 1;
}

@media (max-width: 450px) {
  .browse-navigation button,
  .browse-navigation select {
    padding-inline: 5px;
  }
}

@media (max-width: 365px) {
  .browse-navigation {
    grid-template-columns: repeat(4, minmax(0, 1fr));
  }

  .browse-navigation select {
    grid-column: 1 / -1;
    grid-row: 1;
  }
}
</style>
