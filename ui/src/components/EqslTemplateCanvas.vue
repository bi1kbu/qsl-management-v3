<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { EqslLayout } from '../eqsl-template-api'
import {
  eqslPointerDelta,
  moveEqslBox,
  resizeEqslBox,
  type EqslBoxGeometry,
} from '../eqsl-template-geometry'

const props = defineProps<{
  layout: EqslLayout
  selectedId: string
  backgroundUrl: string
  previewUrl: string
  previewStale?: boolean
  disabled?: boolean
}>()
const emit = defineEmits<{
  select: [id: string]
  change: [id: string, geometry: EqslBoxGeometry]
  interaction: [active: boolean]
}>()
const surface = ref<HTMLElement>()
const imageFailed = ref(false)
watch(
  () => [props.backgroundUrl, props.previewUrl],
  () => {
    imageFailed.value = false
  },
)
const size = computed(() => ({
  width: Math.max(1, props.layout.width),
  height: Math.max(1, props.layout.height),
}))
let drag:
  | {
      id: string
      pointer: number
      x: number
      y: number
      box: EqslBoxGeometry
      resize: boolean
      display: { width: number; height: number }
    }
  | undefined

function start(event: PointerEvent, id: string, resize = false) {
  emit('select', id)
  if (props.disabled || event.button !== 0 || !surface.value) return
  const box = props.layout.elements.find((item) => item.id === id)
  if (!box) return
  ;(event.currentTarget as HTMLElement).closest<HTMLElement>('[role="button"]')?.focus()
  event.preventDefault()
  event.stopPropagation()
  const bounds = surface.value.getBoundingClientRect()
  drag = {
    id,
    pointer: event.pointerId,
    x: event.clientX,
    y: event.clientY,
    box: { x: box.x, y: box.y, width: box.width, height: box.height },
    resize,
    display: { width: bounds.width, height: bounds.height },
  }
  surface.value.setPointerCapture(event.pointerId)
  emit('interaction', true)
}

function move(event: PointerEvent) {
  if (!drag || drag.pointer !== event.pointerId) return
  const delta = eqslPointerDelta(
    event.clientX - drag.x,
    event.clientY - drag.y,
    drag.display,
    size.value,
  )
  const geometry = drag.resize
    ? resizeEqslBox(drag.box, delta.x, delta.y, size.value)
    : moveEqslBox(drag.box, delta.x, delta.y, size.value)
  emit('change', drag.id, geometry)
}

function end(event: PointerEvent) {
  if (!drag || event.pointerId !== drag.pointer) return
  drag = undefined
  if (surface.value?.hasPointerCapture(event.pointerId))
    surface.value.releasePointerCapture(event.pointerId)
  emit('interaction', false)
}

function keyboard(event: KeyboardEvent, id: string) {
  if (props.disabled || !['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown'].includes(event.key))
    return
  const box = props.layout.elements.find((item) => item.id === id)
  if (!box) return
  event.preventDefault()
  const distance = event.shiftKey ? 10 : 1
  const dx = event.key === 'ArrowLeft' ? -distance : event.key === 'ArrowRight' ? distance : 0
  const dy = event.key === 'ArrowUp' ? -distance : event.key === 'ArrowDown' ? distance : 0
  emit(
    'change',
    id,
    event.altKey ? resizeEqslBox(box, dx, dy, size.value) : moveEqslBox(box, dx, dy, size.value),
  )
}
</script>

<template>
  <div class="qsl-space-y-2">
    <div
      ref="surface"
      class="eqsl-canvas qsl-relative qsl-w-full qsl-overflow-hidden qsl-border qsl-border-gray-300 qsl-bg-white"
      :style="{ aspectRatio: `${size.width} / ${size.height}` }"
      @pointermove="move"
      @pointerup="end"
      @pointercancel="end"
      @lostpointercapture="end"
    >
      <img
        v-if="(previewUrl || backgroundUrl) && !imageFailed"
        :src="previewUrl || backgroundUrl"
        :alt="previewUrl ? '实际通联生成的电子卡预览' : '模板底图，尚未生成通联预览'"
        class="qsl-absolute qsl-inset-0 qsl-h-full qsl-w-full qsl-select-none"
        :style="{
          objectFit: previewUrl ? 'fill' : layout.backgroundFit === 'COVER' ? 'cover' : 'contain',
        }"
        draggable="false"
        @error="imageFailed = true"
      />
      <span
        v-if="imageFailed"
        class="qsl-absolute qsl-inset-0 qsl-grid qsl-place-items-center qsl-text-sm qsl-text-red-600"
        >图片读取失败，请重新读取或选择底图。</span
      >
      <div
        v-for="(box, index) in layout.elements"
        :key="box.id"
        role="button"
        tabindex="0"
        :aria-label="`文本框 ${index + 1}：${box.content}`"
        :aria-pressed="selectedId === box.id"
        :aria-disabled="disabled"
        class="eqsl-box qsl-absolute qsl-border qsl-border-dashed focus:qsl-outline focus:qsl-outline-2"
        :class="
          selectedId === box.id
            ? 'qsl-border-blue-600 qsl-ring-1 qsl-ring-blue-600'
            : 'qsl-border-gray-500'
        "
        :style="{
          left: `${(box.x / size.width) * 100}%`,
          top: `${(box.y / size.height) * 100}%`,
          width: `${(box.width / size.width) * 100}%`,
          height: `${(box.height / size.height) * 100}%`,
        }"
        @focus="emit('select', box.id)"
        @click="emit('select', box.id)"
        @pointerdown="start($event, box.id)"
        @keydown="keyboard($event, box.id)"
      >
        <span
          v-if="!previewUrl"
          class="qsl-block qsl-truncate qsl-bg-white/80 qsl-px-1 qsl-text-xs qsl-text-gray-700"
          >{{ index + 1 }} · {{ box.content || '空文本框' }}</span
        >
        <span
          v-if="selectedId === box.id && !disabled"
          class="eqsl-resize qsl-absolute qsl-bottom-0 qsl-right-0 qsl-h-4 qsl-w-4 qsl-border qsl-border-white qsl-bg-blue-600"
          aria-hidden="true"
          @pointerdown.stop="start($event, box.id, true)"
        />
      </div>
    </div>
    <p class="qsl-text-xs qsl-text-gray-500">
      {{
        previewUrl && !previewStale
          ? '当前通联的实际 PNG 预览；边框不会出现在卡图中。'
          : previewUrl
            ? '上次生成的 PNG；文字位置可能与正在调整的边框不同。'
            : '布局示意，文字排版以选择通联后生成的 PNG 为准。'
      }}
    </p>
    <p v-if="!disabled && selectedId" class="qsl-text-xs qsl-text-gray-500">
      拖动边框移动，右下角调整大小；方向键微调，Shift 加速，Alt＋方向键调整大小。
    </p>
  </div>
</template>

<style scoped>
.eqsl-box {
  touch-action: none;
  cursor: move;
}
.eqsl-resize {
  cursor: nwse-resize;
}
</style>
