<script setup lang="ts">
import { Toast, VAlert, VButton, VCard } from '@halo-dev/components'
import { ref, watch } from 'vue'
import { writeFailure } from '../api'
import { receivedCardApi, type CardReceivedLinks } from '../received-card-api'
import { receivedTypeText } from '../received-form'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import { useScopedRequest } from '../use-scoped-request'
import RequestState from './RequestState.vue'

const props = defineProps<{
  callsignId: string
  cardId: string
  refreshToken?: number
  disabled?: boolean
  canMatch?: boolean
}>()
const emit = defineEmits<{ changed: [] }>()
const links = useScopedRequest<CardReceivedLinks>()
const matching = ref(false)
const matchError = ref('')
const { timeZone } = useTimeDisplay()
const load = () => links.run(() => receivedCardApi.forCard(props.callsignId, props.cardId))
watch([() => props.callsignId, () => props.cardId, () => props.refreshToken], load, {
  immediate: true,
})
async function resumeMatching() {
  if (matching.value || props.disabled || !props.canMatch) return
  matching.value = true
  matchError.value = ''
  try {
    await receivedCardApi.resumeCardMatching(props.callsignId, props.cardId)
    await load()
    emit('changed')
    Toast.success('收卡匹配已完成')
  } catch (cause) {
    matchError.value = writeFailure(cause).message
  } finally {
    matching.value = false
  }
}
</script>
<template>
  <VCard title="回卡来源与收到实物关联">
    <RequestState :loading="links.loading.value" :failure="links.failure.value" @retry="load" />
    <template v-if="links.data.value">
      <VAlert
        v-if="links.data.value.matchPending"
        type="warning"
        title="收卡匹配待继续"
        :closable="false"
      />
      <VAlert
        v-if="matchError"
        type="error"
        title="收卡匹配未完成"
        :description="matchError"
        :closable="false"
      />
      <VButton
        v-if="links.data.value.matchPending && canMatch"
        :disabled="disabled || matching"
        :loading="matching"
        @click="resumeMatching"
        >继续匹配收卡</VButton
      >
      <div v-if="links.data.value.source" class="qsl-mb-3 qsl-space-y-2 qsl-text-sm">
        <p v-if="!links.data.value.source.viewable">此卡从收到实物直接创建；来源实物无查看权限。</p>
        <template v-else>
          <p>
            创建来源：{{ links.data.value.source.receivedNumber }} ·
            {{
              links.data.value.source.kind
                ? receivedTypeText(links.data.value.source.kind)
                : '类型未知'
            }}
            · {{ links.data.value.source.call || '对方呼号未知'
            }}<span v-if="links.data.value.source.softDeleted"> · 实物已删除</span>
          </p>
          <VButton
            v-if="links.data.value.source.receivedItemId"
            :disabled="disabled"
            :route="{
              name: 'QslReceivedDetail',
              params: { receivedId: links.data.value.source.receivedItemId },
              query: { callsignId },
            }"
            >查看来源实物</VButton
          >
        </template>
      </div>
      <p v-if="!links.data.value.items.length" class="qsl-text-sm qsl-text-gray-600">
        尚无收到实物关联。
      </p>
      <div
        v-for="(link, index) in links.data.value.items"
        :key="index"
        class="qsl-space-y-2 qsl-border-b qsl-py-3 qsl-text-sm"
      >
        <p>
          {{ link.current ? '当前关联' : '历史关联'
          }}<template v-if="link.viewable">
            · {{ link.receivedNumber }} ·
            {{ link.kind ? receivedTypeText(link.kind) : '类型未知' }} ·
            {{ link.call || '对方呼号未知'
            }}<span v-if="link.receivedDeleted"> · 实物已删除</span></template
          >
        </p>
        <p v-if="!link.viewable" class="qsl-text-gray-500">关联实物无查看权限。</p>
        <template v-else>
          <p>
            {{ link.actor || '操作者未知' }} ·
            {{ link.at ? displayTimeText(displayInstant(link.at, timeZone)) : '时间未知' }}
          </p>
          <p v-if="link.reason" class="qsl-whitespace-pre-wrap">关联原因：{{ link.reason }}</p>
          <p v-if="link.unlink" class="qsl-whitespace-pre-wrap">
            解除：{{ link.unlink.actor }} ·
            {{ displayTimeText(displayInstant(link.unlink.at, timeZone)) }} ·
            {{ link.unlink.reason }}
          </p>
          <VButton
            v-if="link.receivedItemId"
            :disabled="disabled"
            :route="{
              name: 'QslReceivedDetail',
              params: { receivedId: link.receivedItemId },
              query: { callsignId },
            }"
            >查看收到实物</VButton
          >
        </template>
      </div>
      <p class="qsl-mt-3 qsl-text-xs qsl-text-gray-500">
        创建来源保留历史，不因解除或释放改变；实物关联不代表QSO确认或对方收件确认。
      </p>
    </template>
  </VCard>
</template>
