<script setup lang="ts">
import { Dialog } from '@halo-dev/components'
import { ref } from 'vue'
import { receivedSourceOptions, type ReceivedForm, type ReceivedType } from '../received-form'
const form = defineModel<ReceivedForm>({ required: true })
const props = defineProps<{ disabled: boolean }>()
const selectionRevision = ref(0)
function changeKind(kind: ReceivedType) {
  if (props.disabled || kind === form.value.kind) return
  const change = () => {
    form.value.kind = kind
    if (kind !== 'OTHER') form.value.name = ''
  }
  if (kind !== 'OTHER' && form.value.name)
    Dialog.warning({
      title: '切换实物类型并清空名称？',
      description: 'QSL卡和眼球卡不保存纪念物名称。切换会清空已填名称，其他输入保留。',
      confirmText: '清空名称并切换',
      cancelText: '保留当前类型',
      showCancel: true,
      onConfirm: change,
      onCancel: () => {
        selectionRevision.value++
      },
    })
  else change()
}
</script>
<template>
  <div class="qsl-space-y-3">
    <div class="qsl-grid qsl-gap-3 md:qsl-grid-cols-2">
      <FormKit
        :key="selectionRevision"
        :model-value="form.kind"
        @update:model-value="changeKind"
        type="select"
        label="实物类型 *"
        :options="[
          { label: 'QSL 卡', value: 'QSL' },
          { label: '眼球卡', value: 'EYEBALL' },
          { label: '其他纪念物', value: 'OTHER' },
        ]"
        :disabled="disabled"
        :delay="0"
      />
      <FormKit
        v-model="form.call"
        type="text"
        maxlength="64"
        :label="form.kind === 'OTHER' ? '对方完整呼号（选填）' : '对方完整呼号 *'"
        :help="form.kind === 'OTHER' ? '未知可留空。' : '按收到实物所记载的完整呼号填写。'"
        :disabled="disabled"
        :delay="0"
      />
      <FormKit
        v-model="form.receivedDate"
        type="date"
        label="收到日期（UTC）*"
        help="只保存填写的日期，不录入时间或换算时区。"
        :disabled="disabled"
        :delay="0"
      />
      <FormKit
        v-model="form.source"
        type="select"
        label="来源（选填）"
        :options="receivedSourceOptions"
        :disabled="disabled"
        :delay="0"
      />
      <FormKit
        v-if="form.kind === 'OTHER'"
        v-model="form.name"
        type="text"
        label="纪念物名称（选填）"
        maxlength="500"
        :disabled="disabled"
        :delay="0"
      />
    </div>
    <FormKit
      v-model="form.note"
      type="textarea"
      label="备注（选填）"
      maxlength="2000"
      :disabled="disabled"
      :delay="0"
    />
  </div>
</template>
