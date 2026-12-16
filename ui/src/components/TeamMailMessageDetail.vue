<script setup lang="ts">
import { VAlert, VButton, VCard } from '@halo-dev/components'
import { teamMailStateLabels, type TeamMailMessage } from '../team-mail-api'
import { displayInstant, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'

defineProps<{ message: TeamMailMessage; busy?: boolean }>()
defineEmits<{ 'retry-audit': [message: TeamMailMessage] }>()
const { timeZone } = useTimeDisplay()
</script>

<template>
  <VCard title="邮件内容与结果">
    <div class="qsl-space-y-3">
      <VAlert
        :closable="false"
        :type="
          message.state === 'SUBMITTED_TO_SMTP'
            ? 'success'
            : message.state === 'FAILED'
              ? 'error'
              : 'warning'
        "
        :title="teamMailStateLabels[message.state]"
        :description="
          message.failure ||
          (message.state === 'SUBMITTED_TO_SMTP'
            ? '该结果表示 SMTP 服务器接受了邮件，不代表最终送达。'
            : message.state === 'STARTED'
              ? '请稍后查询原发送结果。'
              : '保留本次结果，不重试这封邮件。')
        "
      />
      <VAlert
        v-if="message.auditPending"
        type="warning"
        :closable="false"
        title="发送记录审计待补记"
      >
        <template #actions
          ><VButton :disabled="busy" @click="$emit('retry-audit', message)"
            >补记审计</VButton
          ></template
        >
      </VAlert>
      <dl class="qsl-grid qsl-gap-3 qsl-text-sm sm:qsl-grid-cols-2">
        <div>
          <dt class="qsl-text-gray-500">收件人</dt>
          <dd class="qsl-break-all">{{ message.recipient }}</dd>
        </div>
        <div>
          <dt class="qsl-text-gray-500">发件人／默认回复地址</dt>
          <dd class="qsl-break-all">
            {{ message.senderName }} &lt;{{ message.senderAddress }}&gt;
          </dd>
        </div>
        <div>
          <dt class="qsl-text-gray-500">操作人</dt>
          <dd>{{ message.createdBy }}</dd>
        </div>
        <div>
          <dt class="qsl-text-gray-500">提交时间</dt>
          <dd>{{ displayTimeText(displayInstant(message.createdAt, timeZone)) }}</dd>
        </div>
      </dl>
      <p class="qsl-break-words qsl-font-medium">{{ message.subject }}</p>
      <p class="qsl-whitespace-pre-wrap qsl-break-words qsl-text-sm">
        {{ message.body || '（正文为空）' }}
      </p>
    </div>
  </VCard>
</template>
