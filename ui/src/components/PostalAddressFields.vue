<script setup lang="ts">
import { Toast } from '@halo-dev/components'
import { computed, onBeforeUnmount, onMounted, useTemplateRef } from 'vue'
import { bindPostalSuggestions } from '../../../src/main/resources/static/postal-suggestions.js'
import '../../../src/main/resources/static/postal-suggestions.css'
import { hasPostalLineBreak, postalAddressIssue, postalPasteIssue } from '../postal-address'

const props = defineProps<{
  country: string | null
  addressLine1: string | null
  addressLine2: string
  english?: boolean
  countryRequired?: boolean
  detailOptional?: boolean
  disabled?: boolean
  detailHelp?: string
}>()
const emit = defineEmits<{
  'update:country': [value: string]
  'update:addressLine1': [value: string]
  'update:addressLine2': [value: string]
}>()

const countryField = useTemplateRef<HTMLDivElement>('countryField')
const regionField = useTemplateRef<HTMLDivElement>('regionField')
let unbind: (() => void) | undefined
onMounted(() => {
  const country = countryField.value?.querySelector('input')
  const region = regionField.value?.querySelector('input')
  if (!country || !region) {
    Toast.warning('地址联想暂不可用，仍可手工填写。')
    return
  }
  unbind = bindPostalSuggestions(country, region, props.english)
})
onBeforeUnmount(() => unbind?.())

// 卡面和 QRZ 仍是原始文本。多行候选须先完整显示，交由用户整理。
const multiline = computed(() => hasPostalLineBreak(props.addressLine2))
const issue = computed(() => postalAddressIssue(props))

function guardPaste(event: ClipboardEvent) {
  const warning = postalPasteIssue(event.clipboardData?.getData('text/plain') ?? '')
  if (!warning) return
  event.preventDefault()
  Toast.warning(warning)
}
</script>

<template>
  <div ref="countryField" class="qsl-postal-field qsl-col-span-full">
    <FormKit
      :model-value="country ?? ''"
      type="text"
      :label="countryRequired ? '国家或地区 *' : '国家或地区'"
      placeholder="输入中文名、英文名或国家代码"
      autocomplete="off"
      :required="countryRequired"
      :validation="countryRequired ? 'required' : undefined"
      maxlength="200"
      :disabled="disabled"
      :delay="0"
      @paste="guardPaste"
      @update:model-value="emit('update:country', $event)"
    />
  </div>
  <div ref="regionField" class="qsl-postal-field qsl-col-span-full">
    <FormKit
      :model-value="addressLine1 ?? ''"
      type="text"
      label="地址第一行 · 行政区"
      placeholder="省、州或市（选填，可继续补写区县）"
      autocomplete="off"
      maxlength="2000"
      :disabled="disabled"
      :delay="0"
      @paste="guardPaste"
      @update:model-value="emit('update:addressLine1', $event)"
    />
  </div>
  <FormKit
    :key="multiline ? 'raw' : 'detail'"
    :model-value="addressLine2"
    :type="multiline ? 'textarea' : 'text'"
    outer-class="qsl-col-span-full"
    :label="'地址第二行 · 街道、门牌号等' + (detailOptional ? '' : ' *')"
    :required="!detailOptional"
    :validation="detailOptional ? undefined : 'required'"
    :help="detailHelp"
    maxlength="2000"
    :disabled="disabled"
    :delay="0"
    @paste="!multiline && guardPaste($event)"
    @update:model-value="emit('update:addressLine2', $event)"
  />
  <p v-if="issue" class="qsl-col-span-full qsl-text-sm qsl-text-red-600" role="alert">
    {{ issue }}
  </p>
</template>
