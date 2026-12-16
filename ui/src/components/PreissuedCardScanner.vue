<script setup lang="ts">
import { VButton } from '@halo-dev/components'
import { nextTick, onScopeDispose, ref } from 'vue'
import { scannedPreissuedCardId } from '../preissued-card-api'

defineProps<{ disabled?: boolean }>()
const emit = defineEmits<{ scan: [cardId: string]; failure: [message: string] }>()
interface Detector {
  detect(source: HTMLVideoElement): Promise<{ rawValue: string }[]>
}
type DetectorConstructor = new (options: { formats: string[] }) => Detector
const detectorClass = (globalThis as { BarcodeDetector?: DetectorConstructor }).BarcodeDetector
const supported = !!detectorClass && !!navigator.mediaDevices?.getUserMedia
const video = ref<HTMLVideoElement>()
const scanning = ref(false)
const starting = ref(false)
let stream: MediaStream | undefined
let timer: ReturnType<typeof setTimeout> | undefined
let revision = 0

function stop() {
  revision++
  clearTimeout(timer)
  stream?.getTracks().forEach((track) => track.stop())
  stream = undefined
  scanning.value = false
  starting.value = false
}
onScopeDispose(stop)

async function start() {
  if (!detectorClass || scanning.value || starting.value) return
  stop()
  const current = revision
  starting.value = true
  try {
    const acquired = await navigator.mediaDevices.getUserMedia({
      video: { facingMode: { ideal: 'environment' } },
      audio: false,
    })
    if (current !== revision) {
      acquired.getTracks().forEach((track) => track.stop())
      return
    }
    stream = acquired
    scanning.value = true
    await nextTick()
    if (!video.value || current !== revision) return
    video.value.srcObject = stream
    await video.value.play()
    const detector = new detectorClass({ formats: ['qr_code'] })
    const detect = async () => {
      if (current !== revision || !video.value) return
      try {
        const results = await detector.detect(video.value)
        if (current !== revision) return
        if (results.length) {
          const cardId = scannedPreissuedCardId(results[0].rawValue)
          stop()
          emit('scan', cardId)
          return
        }
        timer = setTimeout(() => void detect(), 180)
      } catch (error) {
        if (current !== revision) return
        stop()
        emit('failure', error instanceof Error ? error.message : '二维码读取失败，请填写卡号。')
      }
    }
    void detect()
  } catch (error) {
    if (current !== revision) return
    stop()
    emit(
      'failure',
      `无法使用相机扫码：${error instanceof Error ? error.message : '请检查相机权限'}。可使用扫码枪或填写完整卡号。`,
    )
  } finally {
    if (current === revision) starting.value = false
  }
}
</script>

<template>
  <div class="qsl-space-y-2">
    <div v-if="supported" class="qsl-flex qsl-gap-2">
      <VButton v-if="!scanning" :disabled="disabled" :loading="starting" @click="start">
        相机扫码
      </VButton>
      <VButton v-if="scanning || starting" @click="stop">关闭相机</VButton>
    </div>
    <p v-else class="qsl-text-xs qsl-text-gray-500">
      当前浏览器不支持相机识码；可使用扫码枪输入或填写完整卡号。
    </p>
    <video
      v-if="scanning"
      ref="video"
      class="qsl-max-h-64 qsl-w-full qsl-rounded qsl-bg-black"
      muted
      playsinline
      aria-label="预制卡二维码扫描画面"
    />
  </div>
</template>
