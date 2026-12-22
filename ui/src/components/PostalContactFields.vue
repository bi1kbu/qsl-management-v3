<script setup lang="ts">
import PostalAddressFields from './PostalAddressFields.vue'
import type { PostalContact } from '../parcel-api'

const model = defineModel<PostalContact>({ required: true })
withDefaults(defineProps<{ disabled?: boolean; showEmail?: boolean }>(), { showEmail: true })
</script>

<template>
  <div class="qsl-grid qsl-gap-x-6 md:qsl-grid-cols-2">
    <FormKit
      v-model="model.recipient"
      type="text"
      label="收件人"
      validation="required"
      maxlength="200"
      :disabled="disabled"
    />
    <PostalAddressFields
      v-model:country="model.country"
      v-model:address-line1="model.addressLine1"
      v-model:address-line2="model.addressLine2"
      detail-help="请核对本次实际寄送地址，保存后不随通联记录或其他资料变化。"
      :disabled="disabled"
    />
    <FormKit
      v-model="model.postalCode"
      type="text"
      label="邮编"
      maxlength="32"
      :disabled="disabled"
    />
    <FormKit v-model="model.phone" type="text" label="电话" maxlength="64" :disabled="disabled" />
    <FormKit
      v-if="showEmail"
      v-model="model.email"
      type="email"
      label="邮箱"
      maxlength="320"
      help="选填，仅用于记录收件联系方式。"
      :disabled="disabled"
    />
  </div>
</template>
