<script setup lang="ts">
import type { BureauInput } from '../bureau-api'

const form = defineModel<BureauInput>({ required: true })
</script>

<template>
  <div class="qsl-grid qsl-gap-4 sm:qsl-grid-cols-2">
    <FormKit
      outer-class="!qsl-py-0"
      v-model="form.name"
      type="text"
      label="卡片局名称 *"
      required
      :maxlength="200"
      :delay="0"
    />
    <FormKit
      outer-class="!qsl-py-0"
      v-model="form.country"
      type="text"
      label="国家/地区 *"
      required
      :maxlength="200"
      :delay="0"
    />
    <FormKit
      outer-class="!qsl-py-0"
      v-model="form.recipient"
      type="text"
      label="收件名称 *"
      required
      :maxlength="200"
      :delay="0"
    />
    <FormKit
      outer-class="!qsl-py-0"
      v-model="form.postalCode"
      type="text"
      label="邮编"
      :maxlength="40"
      :delay="0"
    />
  </div>
  <FormKit
    outer-class="!qsl-py-0"
    v-model="form.address"
    type="textarea"
    label="完整中转地址 *"
    required
    :maxlength="2000"
    :delay="0"
  />
  <FormKit
    outer-class="!qsl-py-0"
    v-model="form.serviceArea"
    type="textarea"
    label="服务范围"
    :maxlength="1000"
    :delay="0"
  />
  <div class="qsl-grid qsl-gap-4 sm:qsl-grid-cols-2">
    <FormKit
      outer-class="!qsl-py-0"
      v-model="form.phone"
      type="tel"
      label="电话"
      :maxlength="100"
      :delay="0"
    />
    <FormKit
      outer-class="!qsl-py-0"
      v-model="form.email"
      type="email"
      label="邮箱"
      :maxlength="320"
      :delay="0"
    />
  </div>
  <FormKit
    outer-class="!qsl-py-0"
    v-model="form.instructions"
    type="textarea"
    label="接收说明"
    :maxlength="2000"
    :delay="0"
  />
  <FormKit
    outer-class="!qsl-py-0"
    v-model="form.verifiedAt"
    type="text"
    label="最近核实时间（UTC）"
    help="选填；格式YYYY-MM-DDTHH:mm，可附秒及最多9位小数或直接粘贴UTC ISO时间。未知时留空。"
    :delay="0"
  />
  <label class="qsl-flex qsl-items-center qsl-gap-2 qsl-text-sm">
    <input v-model="form.enabled" type="checkbox" />启用卡片局
  </label>
  <p class="qsl-text-xs qsl-text-gray-500">
    启用和停用均须保存完整资料；只有启用且未软删除的卡片局可供新业务选择。
  </p>
</template>
