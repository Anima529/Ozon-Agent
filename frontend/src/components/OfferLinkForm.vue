<script setup>
import { ref } from 'vue'

defineProps({
  collecting: Boolean,
})
const emit = defineEmits(['collect'])
const link = ref('')

/** 将当前输入交给导入入口，失败时保留原链接供用户修改。 */
function submitLink() {
  emit('collect', link.value.trim())
}
</script>

<template>
  <form class="offer-link-form" @submit.prevent="submitLink">
    <label>
      <span>1688 商品链接</span>
      <input v-model="link" type="url" required :disabled="collecting"
        placeholder="https://detail.1688.com/offer/…" autocomplete="off" spellcheck="false">
    </label>
    <button type="submit" class="accent-button" :disabled="collecting">
      {{ collecting ? '采集中…' : '导入链接' }}
    </button>
    <small v-if="collecting" role="status">正在后台采集，完成后会在这里显示规格。如需登录或验证，可手动切到新开的 1688 标签页。</small>
  </form>
</template>

<style scoped>
.offer-link-form {
  display: flex;
  flex-wrap: wrap;
  align-items: end;
  gap: 8px;
  margin-block: 20px 10px;
  max-width: 36rem;
}
label {
  display: grid;
  gap: 5px;
  flex: 1 1 13rem;
  min-width: 0;
  font-size: 14px;
  font-weight: 600;
}
input {
  width: 100%;
  min-height: 44px;
  padding: 8px 11px;
  border: 1px solid #9eac98;
  border-radius: 7px;
  background: var(--surface);
  color: var(--ink);
}
button {
  min-height: 44px;
  white-space: nowrap;
}
small {
  flex-basis: 100%;
}

.cover-link-form {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  gap: 8px 10px;
  max-width: none;
  margin: 0;
}
.cover-link-form input,
.cover-link-form button {
  min-height: 48px;
}
.cover-link-form small {
  grid-column: 1 / -1;
}
@media (max-width: 520px) {
  .cover-link-form {
    grid-template-columns: minmax(0, 1fr);
  }
  .cover-link-form button {
    justify-content: center;
  }
}
</style>
