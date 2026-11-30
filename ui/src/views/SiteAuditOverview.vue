<script setup lang="ts">
import { VButton, VCard } from '@halo-dev/components'
import AuditRetentionPanel from '../components/AuditRetentionPanel.vue'
</script>

<template>
  <div class="qsl-space-y-4">
    <div class="qsl-grid qsl-gap-4 lg:qsl-grid-cols-3">
      <VCard title="全站系统日志">
        <p class="qsl-text-sm qsl-text-gray-600">按日期、操作者或对象查询全站操作记录。</p>
        <template #footer
          ><VButton :route="{ name: 'QslSiteAuditLog' }">查看全站系统日志</VButton></template
        >
      </VCard>
      <VCard title="分呼号通联记录">
        <p class="qsl-text-sm qsl-text-gray-600">按呼号实例核查通联及对应的操作记录。</p>
        <template #footer
          ><VButton :route="{ name: 'QslSiteQsos' }">查看分呼号通联记录</VButton></template
        >
      </VCard>
      <VCard title="分呼号卡片纪录">
        <p class="qsl-text-sm qsl-text-gray-600">按呼号实例核查卡片、办理状态及操作记录。</p>
        <template #footer
          ><VButton :route="{ name: 'QslSiteCards' }">查看分呼号卡片纪录</VButton></template
        >
      </VCard>
    </div>
    <AuditRetentionPanel />
  </div>
</template>
