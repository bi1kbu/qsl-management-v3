<script setup lang="ts">
import PageHeaderContext from '../components/PageHeaderContext.vue'
import { IconBookRead, VButton, VCard, VPageHeader } from '@halo-dev/components'
</script>
<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="公共资料">
      <template #icon><IconBookRead /></template>
      <template #actions><PageHeaderContext scope="公共资料" /></template>
    </VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <div class="qsl-grid qsl-gap-4 md:qsl-grid-cols-2">
        <VCard title="呼号档案"
          ><VButton :route="{ name: 'QslSharedProfiles' }">查看呼号档案</VButton></VCard
        >
        <VCard title="电台设备库"
          ><VButton :route="{ name: 'QslEquipmentModels' }">查看电台设备库</VButton></VCard
        >
        <VCard title="卡片局名录"
          ><VButton :route="{ name: 'QslBureaus' }">查看卡片局名录</VButton></VCard
        >
      </div>
    </div>
  </section>
</template>
