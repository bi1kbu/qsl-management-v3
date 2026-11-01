<script setup lang="ts">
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
    <FormKit
      v-model="model.country"
      type="text"
      label="国家/地区"
      maxlength="200"
      :disabled="disabled"
    />
    <div class="md:qsl-col-span-2">
      <FormKit
        v-model="model.address"
        type="textarea"
        label="通信地址"
        validation="required"
        maxlength="2000"
        help="请核对本次实际寄送地址，保存后不随通联记录或其他资料变化。"
        :disabled="disabled"
      />
    </div>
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
      help="可留空，本轮不会发送通知邮件。"
      :disabled="disabled"
    />
  </div>
</template>
