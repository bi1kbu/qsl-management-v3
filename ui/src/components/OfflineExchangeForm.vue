<script setup lang="ts">
import type { OfflineExchange } from '../eyeball-api'
const offline = defineModel<OfflineExchange>({ required: true })
defineProps<{ disabled: boolean }>()
const choices = [
  { label: '未知', value: 'UNKNOWN' },
  { label: '已给', value: 'GIVEN' },
  { label: '未给', value: 'NOT_GIVEN' },
]
</script>
<template>
  <div class="qsl-space-y-3">
    <FormKit
      v-model="offline.occasion"
      type="text"
      label="交换场合名称 *"
      help="填写本次实际交换场合，创建卡片时会保存到卡面。"
      maxlength="500"
      :disabled="disabled"
      :delay="0"
    />
    <div class="qsl-grid qsl-gap-3 md:qsl-grid-cols-2">
      <FormKit
        v-model="offline.ownGiving"
        type="select"
        label="我方历史给卡声明"
        :options="choices"
        help="可记录没有具体卡片资料的历史事实，不占库存；与下面的逐卡面交汇总分别保留。"
        :disabled="disabled"
        :delay="0"
      />
      <FormKit
        v-model="offline.partnerGiving"
        type="select"
        label="对方给卡事实"
        :options="choices"
        help="独立记录对方是否给卡，不代表我方已建卡或已面交。"
        :disabled="disabled"
        :delay="0"
      />
    </div>
    <FormKit
      v-model="offline.note"
      type="textarea"
      label="登记备注（仅后台，选填）"
      help="此项只记在交换登记上。对方实物的编号和照片可在收卡管理中另行登记。"
      :disabled="disabled"
      :delay="0"
    />
  </div>
</template>
