<script setup lang="ts">
import { VDescription, VDescriptionItem } from '@halo-dev/components'
import type { CallsignInstance } from '../api'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'

defineProps<{ instance: CallsignInstance }>()
const { timeZone } = useTimeDisplay()
</script>

<template>
  <VDescription>
    <VDescriptionItem label="主呼号" :content="instance.callsign" />
    <VDescriptionItem label="实例 ID" :content="instance.callsignId" />
    <VDescriptionItem label="所有者" :content="instance.ownerUsername" />
    <VDescriptionItem label="默认活动" :content="instance.defaultActivity.name" />
    <VDescriptionItem label="所在网格" :content="instance.profile.grid || '未知'" />
    <VDescriptionItem label="通信地址"
      ><span class="qsl-whitespace-pre-line qsl-break-words">{{
        instance.profile.address || '未知'
      }}</span></VDescriptionItem
    >
    <VDescriptionItem label="收件人" :content="instance.profile.recipient || '未知'" />
    <VDescriptionItem label="邮政编码" :content="instance.profile.postalCode || '未知'" />
    <VDescriptionItem label="国家或地区" :content="instance.profile.country || '未知'" />
    <VDescriptionItem label="联系电话" :content="instance.profile.phone || '未知'" />
    <VDescriptionItem label="电子邮箱" :content="instance.profile.email || '未知'" />
    <VDescriptionItem
      label="创建时间"
      :content="displayTimeText(displayInstant(instance.createdAt, timeZone))"
    />
    <VDescriptionItem
      label="最后修改"
      :content="`${instance.updatedBy} · ${displayTimeText(displayInstant(instance.updatedAt, timeZone))}`"
    />
  </VDescription>
</template>
