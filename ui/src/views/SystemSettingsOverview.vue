<script setup lang="ts">
import { IconSettings, VButton, VCard, VPageHeader } from '@halo-dev/components'
import PageHeaderContext from '../components/PageHeaderContext.vue'
</script>

<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="系统设置">
      <template #icon><IconSettings /></template>
      <template #actions><PageHeaderContext scope="全站" /></template>
    </VPageHeader>
    <div class="qsl-p-4">
      <VCard>
        <div class="qsl-flex qsl-flex-wrap qsl-gap-2">
          <VButton :route="{ name: 'QslBackup' }">备份与恢复</VButton>
          <VButton :route="{ name: 'QslReferenceDataTransfer' }">导入与导出</VButton>
          <VButton :route="{ name: 'QslV2Migration' }">2.x 数据迁移</VButton>
          <VButton :route="{ name: 'QslQrzSettings' }">QRZ邮箱查询设置</VButton>
          <VButton :route="{ name: 'QslEqslFonts' }">电子卡字体</VButton>
          <VButton :route="{ name: 'QslPaperMailSiteSettings' }">纸卡自动通知</VButton>
          <VButton :route="{ name: 'QslTelemetrySettings' }">用户体验改善计划</VButton>
          <VButton :route="{ name: 'QslSharedContestPresets' }">共享竞赛预设</VButton>
        </div>
      </VCard>
    </div>
  </section>
</template>
