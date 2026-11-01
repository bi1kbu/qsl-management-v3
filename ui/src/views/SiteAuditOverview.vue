<script setup lang="ts">
import { VButton, VCard } from '@halo-dev/components'
import AuditRetentionPanel from '../components/AuditRetentionPanel.vue'
</script>

<template>
  <div class="qsl-space-y-4">
    <div class="qsl-grid qsl-gap-4 lg:qsl-grid-cols-3">
      <VCard title="全站系统日志">
        <p class="qsl-text-sm qsl-text-gray-600">
          查询业务操作及字段变化，包含实例业务和站点公共资料。日期范围按 UTC 计算。
        </p>
        <template #footer
          ><VButton :route="{ name: 'QslSiteAuditLog' }">查看全站系统日志</VButton></template
        >
      </VCard>
      <VCard title="分呼号通联记录">
        <p class="qsl-text-sm qsl-text-gray-600">
          明确选择呼号实例，核对真实通联事实及对应操作审计。
        </p>
        <template #footer
          ><VButton :route="{ name: 'QslSiteQsos' }">查看分呼号通联记录</VButton></template
        >
      </VCard>
      <VCard title="分呼号卡片纪录">
        <p class="qsl-text-sm qsl-text-gray-600">
          核对卡片状态、独立快照和操作审计。业务办理仍从原卡片页面进行。
        </p>
        <template #footer
          ><VButton :route="{ name: 'QslSiteCards' }">查看分呼号卡片纪录</VButton></template
        >
      </VCard>
    </div>
    <AuditRetentionPanel />
  </div>
</template>
