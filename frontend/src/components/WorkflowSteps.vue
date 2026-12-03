<script setup>
const props = defineProps({
  steps: { type: Array, required: true },
  current: { type: Number, required: true },
  completed: { type: Number, required: true },
  busy: Boolean,
  activeSteps: { type: Array, required: true },
})
const emit = defineEmits(['select'])

/**
 * 给每个步骤标出完成状态，尚未解锁时说明需要先完成哪一项。
 * @param {number} index 步骤在制作流程中的位置
 * @returns {string} 展示在步骤名称下方的状态说明
 */
function stepStatus(index) {
  if (props.activeSteps[index]) {
    return '进行中'
  }
  if (index > props.completed) {
    return props.steps[index].prerequisite
  }
  if (index < props.completed) {
    return index === props.current ? '已完成 · 当前' : '已完成'
  }
  return index === props.current ? '当前步骤' : '可开始'
}
</script>

<template>
  <nav id="production-steps" class="workflow-steps" aria-label="商品制作步骤" tabindex="-1">
    <ol>
      <li v-for="(step, index) in steps" :key="step.id" :class="{ done: index < completed }">
        <button type="button" :disabled="busy || index > completed"
          :aria-current="index === current ? 'step' : undefined" :aria-busy="activeSteps[index]"
          @click="emit('select', index)">
          <span class="step-marker" aria-hidden="true">
            <span v-if="activeSteps[index]" class="step-spinner"></span>
            <template v-else>{{ index < completed ? '✓' : '0' + (index + 1) }}</template>
          </span>
          <strong>{{ step.name }}</strong>
          <small>{{ stepStatus(index) }}</small>
        </button>
      </li>
    </ol>
  </nav>
</template>

<style scoped>
.workflow-steps {
  position: sticky;
  z-index: 3;
  top: 0;
  margin: 25px 0 18px;
  padding: 14px 0;
  background: var(--surface);
  border-block: 1px solid var(--line);
}

.workflow-steps ol {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  list-style: none;
  padding: 0;
  margin: 0;
}

.workflow-steps li {
  position: relative;
  min-width: 0;
}

.workflow-steps li:not(:last-child)::after {
  content: '';
  position: absolute;
  top: 18px;
  left: calc(50% + 26px);
  width: calc(100% - 52px);
  border-top: 1px dashed #b6c1b4;
  pointer-events: none;
}

.workflow-steps li.done::after {
  border-top: 2px solid #55754b;
}

.workflow-steps button,
.workflow-steps button:hover:not(:disabled) {
  display: grid;
  justify-items: center;
  width: 100%;
  gap: 2px;
  padding: 2px;
  background: transparent;
  border: 0;
  line-height: 1.45;
}

.step-marker {
  display: grid;
  place-items: center;
  width: 32px;
  height: 32px;
  margin-bottom: 5px;
  border: 1px solid #879b7d;
  border-radius: 50%;
  background: var(--surface);
  color: #37522f;
  font: 600 12px var(--mono);
}

.done .step-marker {
  background: #dfebd7;
  border-color: #a6b99d;
}

.step-spinner {
  width: 16px;
  height: 16px;
  border: 2px solid currentColor;
  border-inline-end-color: transparent;
  border-radius: 50%;
  animation: step-spin .85s linear infinite;
}

@keyframes step-spin {
  to {
    transform: rotate(360deg);
  }
}

@media (prefers-reduced-motion: reduce) {
  .step-spinner {
    animation: none;
  }
}

.workflow-steps button[aria-current='step'] .step-marker {
  background: #273c2d;
  border-color: #273c2d;
  color: var(--accent);
  box-shadow: 0 0 0 3px #deebcd;
}

.workflow-steps button:disabled {
  opacity: 1;
  color: #657064;
}

.workflow-steps button:disabled .step-marker {
  color: #667164;
  border-color: #c9d1c5;
  background: #f3f5ef;
}

.workflow-steps button:hover:not(:disabled) strong {
  text-decoration: underline;
  text-underline-offset: 3px;
}

.workflow-steps small {
  font-size: 12px;
  font-weight: 400;
  color: var(--muted);
}

@media (max-width: 650px) {
  .workflow-steps {
    padding: 10px 0;
  }

  .workflow-steps strong {
    font-size: 13px;
  }

  .workflow-steps small {
    font-size: 11px;
  }
}
</style>
