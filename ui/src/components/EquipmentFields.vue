<script setup lang="ts">
import { equipmentCategoryOptions, equipmentLabels, type EquipmentCategory } from '../reference-api'
import EquipmentBrandPicker from './EquipmentBrandPicker.vue'
export interface EquipmentForm {
  category: EquipmentCategory
  brand: string | null
  model: string
  chineseName: string
  aliases: string
  ratedPower: string
  source: string
}
defineProps<{ disabled?: boolean; categoryLocked?: boolean }>()
const form = defineModel<EquipmentForm>({ required: true })
</script>
<template>
  <fieldset :disabled="disabled" class="qsl-space-y-4">
    <div class="qsl-grid qsl-gap-4 sm:qsl-grid-cols-2">
      <FormKit
        v-model="form.category"
        type="select"
        label="类别"
        :options="
          categoryLocked
            ? [{ value: form.category, label: equipmentLabels[form.category] }]
            : equipmentCategoryOptions
        "
        :disabled="categoryLocked"
        :delay="0"
      />
      <div class="qsl-space-y-2">
        <EquipmentBrandPicker v-model="form.brand" :disabled="disabled" />
        <p v-if="form.category === 'ANTENNA'" class="qsl-text-xs qsl-text-gray-500">
          自制天线和偶极、八木等通用类型可选择「无品牌」。
        </p>
      </div>
    </div>
    <div class="qsl-grid qsl-gap-4 sm:qsl-grid-cols-2">
      <FormKit
        v-model="form.model"
        type="text"
        :label="form.category === 'ANTENNA' ? '英文型号 / 类型 *' : '英文型号 *'"
        required
        :delay="0"
      />
      <FormKit
        v-model="form.chineseName"
        type="text"
        :label="form.category === 'ANTENNA' ? '中文型号 / 类型（选填）' : '中文型号（选填）'"
        :delay="0"
      />
    </div>
    <FormKit
      v-model="form.aliases"
      type="textarea"
      label="别名（每行一项）"
      :delay="0"
      help="按实际名称填写，不模糊合并其他型号。"
    />
    <FormKit
      v-model="form.ratedPower"
      type="text"
      label="额定功率（W）"
      :delay="0"
      help="未知留空；额定功率不会代替通联实际发射功率。"
    />
    <FormKit v-model="form.source" type="text" label="公共来源说明" :delay="0" />
  </fieldset>
</template>
