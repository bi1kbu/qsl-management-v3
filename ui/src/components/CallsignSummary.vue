<script setup lang="ts">
import { VDescription, VDescriptionItem } from '@halo-dev/components'
import type { CallsignInstance } from '../api'
import { profileAddressSections } from '../profile-form'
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
    <template v-for="section in profileAddressSections" :key="section.id">
      <VDescriptionItem
        :label="`${section.title} · 收件人`"
        :content="instance.profile[section.recipient] || '未记录'"
      />
      <VDescriptionItem
        :label="`${section.title} · 行政区`"
        :content="instance.profile[section.addressLine1] || '未记录'"
      />
      <VDescriptionItem
        :label="`${section.title} · 详细地址`"
        :content="instance.profile[section.addressLine2] || '未记录'"
      />
      <VDescriptionItem
        :label="`${section.title} · 国家或地区`"
        :content="instance.profile[section.country] || '未记录'"
      />
      <VDescriptionItem
        :label="`${section.title} · 邮政编码`"
        :content="instance.profile[section.postalCode] || '未记录'"
      />
      <VDescriptionItem
        :label="`${section.title} · 电话`"
        :content="instance.profile[section.phone] || '未记录'"
      />
      <VDescriptionItem
        :label="`${section.title} · 邮箱`"
        :content="instance.profile[section.email] || '未记录'"
      />
    </template>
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
