<script setup lang="ts">
import { VButton, vTooltip } from '@halo-dev/components'
import { computed } from 'vue'
import type { EqslTextBox } from '../eqsl-template-api'

const props = defineProps<{
  alignment: EqslTextBox['alignment']
  verticalAlignment?: EqslTextBox['verticalAlignment']
  disabled?: boolean
}>()
const emit = defineEmits<{
  change: [
    value: {
      alignment: EqslTextBox['alignment']
      verticalAlignment: NonNullable<EqslTextBox['verticalAlignment']>
    },
  ]
}>()
const choices = [
  { alignment: 'LEFT', verticalAlignment: 'TOP', label: '左上对齐' },
  { alignment: 'CENTER', verticalAlignment: 'TOP', label: '顶部居中' },
  { alignment: 'RIGHT', verticalAlignment: 'TOP', label: '右上对齐' },
  { alignment: 'LEFT', verticalAlignment: 'MIDDLE', label: '左侧居中' },
  { alignment: 'CENTER', verticalAlignment: 'MIDDLE', label: '水平垂直居中' },
  { alignment: 'RIGHT', verticalAlignment: 'MIDDLE', label: '右侧居中' },
  { alignment: 'LEFT', verticalAlignment: 'BOTTOM', label: '左下对齐' },
  { alignment: 'CENTER', verticalAlignment: 'BOTTOM', label: '底部居中' },
  { alignment: 'RIGHT', verticalAlignment: 'BOTTOM', label: '右下对齐' },
] as const
// Missing vertical alignment is the saved layout's original top-aligned behavior.
const selectedIndex = computed(() =>
  choices.findIndex(
    (choice) =>
      choice.alignment === props.alignment &&
      choice.verticalAlignment === (props.verticalAlignment ?? 'TOP'),
  ),
)
const selectedLabel = computed(() => choices[selectedIndex.value]?.label ?? '对齐方式未知')

function select(index: number) {
  const choice = choices[index]
  if (props.disabled || !choice || index === selectedIndex.value) return
  emit('change', { alignment: choice.alignment, verticalAlignment: choice.verticalAlignment })
}

function navigate(event: KeyboardEvent, index: number) {
  if (props.disabled) return
  const row = Math.floor(index / 3)
  const column = index % 3
  let next: number
  switch (event.key) {
    case 'ArrowLeft':
      next = row * 3 + ((column + 2) % 3)
      break
    case 'ArrowRight':
      next = row * 3 + ((column + 1) % 3)
      break
    case 'ArrowUp':
      next = ((row + 2) % 3) * 3 + column
      break
    case 'ArrowDown':
      next = ((row + 1) % 3) * 3 + column
      break
    case 'Home':
      next = 0
      break
    case 'End':
      next = 8
      break
    default:
      return
  }
  event.preventDefault()
  select(next)
  const group = (event.currentTarget as HTMLElement).closest('[role="radiogroup"]')
  group?.querySelector<HTMLElement>(`[data-alignment-index="${next}"]`)?.focus()
}
</script>

<template>
  <div class="qsl-space-y-2">
    <div class="qsl-text-sm qsl-font-medium">文字对齐</div>
    <div
      role="radiogroup"
      aria-label="文字在文本框内的对齐方式"
      :aria-disabled="disabled"
      class="qsl-grid qsl-w-fit qsl-grid-cols-3 qsl-gap-1"
    >
      <VButton
        v-for="(choice, index) in choices"
        :key="`${choice.verticalAlignment}-${choice.alignment}`"
        v-tooltip="choice.label"
        role="radio"
        :aria-label="choice.label"
        :aria-checked="index === selectedIndex"
        :tabindex="index === selectedIndex || (selectedIndex < 0 && index === 0) ? 0 : -1"
        :data-alignment-index="index"
        :type="index === selectedIndex ? 'secondary' : 'default'"
        :disabled="disabled"
        class="focus-visible:qsl-outline focus-visible:qsl-outline-2 focus-visible:qsl-outline-offset-2"
        @click="select(index)"
        @keydown="navigate($event, index)"
      >
        <template #icon>
          <svg viewBox="0 0 24 24" class="qsl-h-5 qsl-w-5" aria-hidden="true" focusable="false">
            <rect
              x="1.5"
              y="1.5"
              width="21"
              height="21"
              rx="1.5"
              fill="none"
              stroke="currentColor"
              stroke-opacity="0.4"
            />
            <g
              :transform="`translate(${[4, 7, 10][index % 3]}, ${[4, 9, 14][Math.floor(index / 3)]})`"
              stroke="currentColor"
              stroke-width="1.5"
              stroke-linecap="round"
            >
              <path d="M0 0h10 M0 6h10" />
              <path :d="`M${[0, 2, 4][index % 3]} 3h6`" />
            </g>
          </svg>
        </template>
      </VButton>
    </div>
    <p class="qsl-text-xs qsl-text-gray-500" aria-live="polite">当前：{{ selectedLabel }}</p>
  </div>
</template>
