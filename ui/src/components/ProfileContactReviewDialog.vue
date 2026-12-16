<script setup lang="ts">
import { Dialog, IconClose, VAlert, VButton, VModal } from '@halo-dev/components'
import { computed, onMounted } from 'vue'
import type { BasicProfileContact } from '../reference-api'
import { useProfileContactReview } from '../use-profile-contact-review'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{
  subjects: readonly string[]
  cached: ReadonlyMap<string, BasicProfileContact>
  intervalSeconds: number
}>()
const emit = defineEmits<{
  close: []
  saved: [subject: string]
  'session-expired': []
}>()
const {
  index,
  subject,
  finished,
  busy,
  failure,
  needsReread,
  contact,
  profile,
  form,
  results,
  dirty,
  canSave,
  load,
  reread,
  save,
  skip,
} = useProfileContactReview(
  props.subjects,
  props.cached,
  props.intervalSeconds,
  () => emit('session-expired'),
  (subject) => emit('saved', subject),
)
const addresses = computed(
  () => profile.value?.addresses.filter((address) => !address.deleted) ?? [],
)
const savedCount = computed(() => results.value.filter((result) => result.saved).length)
useUnsavedForm(dirty, busy)
onMounted(() => void load())

function discardThen(action: () => void) {
  if (busy.value) return
  if (!dirty.value) return action()
  Dialog.warning({
    title: '放弃当前地址的未保存修改？',
    description: '当前填写内容将被放弃，已保存的邮箱和地址不受影响。',
    confirmText: '放弃修改',
    cancelText: '继续核对',
    showCancel: true,
    onConfirm: action,
  })
}

function closeOnEscape(event: KeyboardEvent) {
  // Halo 内置关闭会先隐藏窗口；先保留需要核对的未保存输入。
  event.stopImmediatePropagation()
  discardThen(() => emit('close'))
}
</script>

<template>
  <VModal
    title="批量完整建档"
    :width="800"
    :mount-to-body="true"
    :layer-closable="false"
    @keyup.esc.capture.stop="closeOnEscape"
  >
    <template #header>
      <div class="qsl-truncate qsl-text-base qsl-font-medium">批量完整建档</div>
      <VButton
        size="sm"
        circle
        :disabled="busy"
        aria-label="关闭核对窗口"
        @click="discardThen(() => emit('close'))"
      >
        <template #icon><IconClose /></template>
      </VButton>
    </template>
    <div class="qsl-space-y-4">
      <p class="qsl-text-sm" role="status">
        {{ finished ? '本次核对结束' : `正在核对 ${index + 1} / ${subjects.length}：${subject}` }}
        · 已保存 {{ savedCount }} 条
      </p>
      <p class="qsl-text-sm qsl-text-gray-600">
        正式邮箱自动保存。请逐项核对QRZ 资料后新增地址组；现有地址、默认地址和收卡方式保持原值。
      </p>
      <VAlert
        v-if="failure"
        type="warning"
        :closable="false"
        title="本条尚未完成"
        :description="failure.message"
      />
      <p v-if="busy" class="qsl-text-sm" role="status">正在读取或保存，请稍候。</p>
      <template v-if="!finished">
        <template v-if="contact?.profile">
          <details open>
            <summary class="qsl-text-sm qsl-font-medium">QRZ 资料原文</summary>
            <pre
              class="qsl-mt-2 qsl-max-h-56 qsl-overflow-auto qsl-whitespace-pre-wrap qsl-break-words qsl-text-sm"
              >{{ contact.profile.rawText || 'QRZ 未提供可识别的地址原文。' }}</pre
            >
            <p
              v-for="notice in contact.profile.notices"
              :key="notice"
              class="qsl-mt-2 qsl-text-sm qsl-text-amber-700"
            >
              {{ notice }}
            </p>
          </details>
          <div v-if="addresses.length" class="qsl-space-y-2">
            <p class="qsl-text-sm qsl-font-medium">已有地址，请核对是否重复</p>
            <div v-for="address in addresses" :key="address.id" class="qsl-space-y-1 qsl-text-sm">
              <p class="qsl-whitespace-pre-wrap qsl-break-words">
                {{ address.recipient }} · {{ address.country }}
                {{ address.address }}
                {{ address.postalCode }}
              </p>
              <p v-if="address.phone || address.email">{{ address.phone }} {{ address.email }}</p>
              <p v-if="address.instructions" class="qsl-whitespace-pre-wrap">
                {{ address.instructions }}
              </p>
              <p v-if="address.source" class="qsl-break-words">来源：{{ address.source }}</p>
            </div>
          </div>
          <form @submit.prevent="save">
            <fieldset
              :disabled="busy || profile?.deleted || profile?.auditPending || failure?.forbidden"
              class="qsl-space-y-4"
            >
              <div class="qsl-grid qsl-gap-4 sm:qsl-grid-cols-2">
                <FormKit
                  v-model="form.recipient"
                  type="text"
                  label="收件人 *"
                  required
                  :delay="0"
                />
                <FormKit v-model="form.country" type="text" label="国家/地区" :delay="0" />
              </div>
              <FormKit
                v-model="form.address"
                type="textarea"
                label="完整地址 *"
                required
                :delay="0"
              />
              <div class="qsl-grid qsl-gap-4 sm:qsl-grid-cols-2">
                <FormKit v-model="form.postalCode" type="text" label="邮编" :delay="0" />
                <FormKit v-model="form.phone" type="tel" label="电话" :delay="0" />
                <FormKit v-model="form.email" type="email" label="地址联系邮箱" :delay="0" />
              </div>
              <FormKit v-model="form.instructions" type="textarea" label="邮寄说明" :delay="0" />
              <FormKit v-model="form.source" type="text" label="公共来源说明" :delay="0" />
              <p class="qsl-text-xs qsl-text-gray-600">
                缺少的字段保持空白，确认保存时记录本次人工核实时间。
              </p>
            </fieldset>
          </form>
        </template>
      </template>
      <ul v-if="results.length" class="qsl-max-h-40 qsl-overflow-auto qsl-text-sm">
        <li v-for="result in results" :key="result.subject">
          {{ result.subject }} · {{ result.message }}
        </li>
      </ul>
    </div>
    <template #footer>
      <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
        <VButton
          v-if="!finished"
          type="secondary"
          :disabled="!canSave"
          :loading="busy"
          @click="save"
          >确认保存并继续</VButton
        >
        <VButton v-if="!finished && (needsReread || failure)" :disabled="busy" @click="reread"
          >重新读取档案并核对</VButton
        >
        <VButton
          v-if="!finished"
          :disabled="busy"
          @click="
            discardThen(() => {
              void load(true)
            })
          "
          >重新获取QRZ 资料</VButton
        >
        <VButton
          v-if="!finished"
          :disabled="busy"
          @click="
            discardThen(() => {
              void skip()
            })
          "
          >跳过此条</VButton
        >
        <VButton :disabled="busy" @click="discardThen(() => emit('close'))">{{
          finished ? '完成' : '关闭'
        }}</VButton>
      </div>
    </template>
  </VModal>
</template>
