<script setup lang="ts">
import { IconBookRead, VButton, VCard, VPageHeader } from '@halo-dev/components'
</script>
<template>
  <section class="qsl-min-w-0">
    <VPageHeader title="公共资料"
      ><template #icon><IconBookRead /></template
    ></VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <p class="qsl-text-xs qsl-text-gray-500">
        范围：团队（站点） · 共享资料与当前呼号实例无关；卡片局由呼号管理员及以上维护
      </p>
      <div class="qsl-grid qsl-gap-4 md:qsl-grid-cols-2">
        <VCard title="呼号档案"
          ><p class="qsl-mb-4 qsl-text-sm qsl-text-gray-600">
            维护对方呼号的曾用资料、联系方式和完整地址组。候选分别保存，不推断共同台站配置。
          </p>
          <VButton :route="{ name: 'QslSharedProfiles' }">查看呼号档案</VButton></VCard
        >
        <VCard title="电台设备库"
          ><p class="qsl-mb-4 qsl-text-sm qsl-text-gray-600">
            维护设备、天线及馈线品牌型号。独立登记型号不会产生呼号曾用记录。
          </p>
          <VButton :route="{ name: 'QslEquipmentModels' }">查看电台设备库</VButton></VCard
        >
        <VCard title="卡片局名录"
          ><p class="qsl-mb-4 qsl-text-sm qsl-text-gray-600">
            查看正式卡片局的中转地址、服务范围和接收说明。呼号管理员及以上可维护资料与启用状态。
          </p>
          <VButton :route="{ name: 'QslBureaus' }">查看卡片局名录</VButton></VCard
        >
      </div>
      <p class="qsl-text-xs qsl-text-gray-500">
        共享资料不展示来源私有通联、卡片或备注；修改和软删除不改变既有业务快照。
      </p>
    </div>
  </section>
</template>
