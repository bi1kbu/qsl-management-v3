<script setup lang="ts">
import { VDescription, VDescriptionItem } from '@halo-dev/components'
import { receivedSourceText, receivedTypeText, type ReceivedForm } from '../received-form'
defineProps<{ fields: ReceivedForm }>()
</script>
<template>
  <VDescription>
    <VDescriptionItem label="实物类型" :content="receivedTypeText(fields.kind)" />
    <VDescriptionItem label="对方完整呼号" :content="fields.call || '未知'" />
    <VDescriptionItem label="收到日期（UTC）" :content="fields.receivedDate || '未记录'" />
    <VDescriptionItem
      v-if="fields.kind === 'OTHER'"
      label="纪念物名称"
      :content="fields.name || '未填写'"
    />
    <VDescriptionItem label="来源" :content="receivedSourceText(fields.source || null)" />
    <VDescriptionItem label="备注" :content="fields.note || '未填写'" />
  </VDescription>
</template>
