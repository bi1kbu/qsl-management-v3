<script setup lang="ts">
import { Dialog, VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, nextTick, ref } from 'vue'
import { useRouter } from 'vue-router'
import { gridMapPath } from '../grid-map-api'
import GridMapSettingsDialog from '../components/GridMapSettingsDialog.vue'
import {
  api,
  requestFailure,
  writeFailure,
  type CallsignInstance,
  type RequestFailure,
} from '../api'
import AuditPendingNotice from '../components/AuditPendingNotice.vue'
import CallsignSummary from '../components/CallsignSummary.vue'
import { profileAddressSections, profileToForm } from '../profile-form'
import { useUnsavedForm } from '../use-unsaved-form'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{
  'instance-updated': [instance: CallsignInstance]
  'access-denied': [failure: RequestFailure]
}>()
const form = ref(profileToForm(props.instance))
const baseline = ref(JSON.stringify(form.value))
const version = ref(props.instance.version)
const dirty = computed(() => JSON.stringify(form.value) !== baseline.value)
const mapEditing = ref(false)
const router = useRouter()
const mapLink = computed(() => gridMapPath(router.options.history.base, props.instance.callsign))
const saving = ref(false)
const reading = ref(false)
const errors = ref<string[]>([])
const errorElement = ref<HTMLElement>()
const success = ref('')
useUnsavedForm(
  dirty,
  computed(() => saving.value || reading.value || mapEditing.value),
)

async function closeMapSettings(refresh: boolean) {
  mapEditing.value = false
  if (refresh && !dirty.value) await readSaved()
}

function openMapSettings() {
  if (!dirty.value && !saving.value && !reading.value) mapEditing.value = true
}

function accept(instance: CallsignInstance) {
  form.value = profileToForm(instance)
  baseline.value = JSON.stringify(form.value)
  version.value = instance.version
  emit('instance-updated', instance)
}

async function fail(error: unknown, writing: boolean) {
  const failure = writing ? writeFailure(error) : requestFailure(error)
  errors.value = [failure.message]
  if (failure.forbidden) emit('access-denied', failure)
  await nextTick()
  errorElement.value?.focus()
}

async function readSaved() {
  reading.value = true
  success.value = ''
  try {
    accept(await api.instance(props.instance.callsignId))
    errors.value = []
  } catch (error) {
    await fail(error, false)
  } finally {
    reading.value = false
  }
}

function reload() {
  if (mapEditing.value) return
  if (dirty.value) {
    Dialog.warning({
      title: '重新读取已保存资料？',
      description: '将以服务器当前资料替换尚未保存的输入，请先保留需要核对的内容。',
      confirmText: '重新读取',
      cancelText: '保留输入',
      showCancel: true,
      onConfirm: readSaved,
    })
  } else void readSaved()
}

async function save() {
  if (
    saving.value ||
    reading.value ||
    mapEditing.value ||
    !props.instance.permissions.p01Operate ||
    props.instance.auditPending
  )
    return
  errors.value = []
  if (!form.value.callsign.trim()) errors.value.push('请填写主呼号。')
  if (form.value.callsign.includes('/'))
    errors.value.push('主呼号不包含 /P、/MM 等后缀；本次实际完整呼号在通联中填写。')
  if (errors.value.length) {
    await nextTick()
    errorElement.value?.focus()
    return
  }
  saving.value = true
  success.value = ''
  try {
    accept(
      await api.updateProfile(props.instance.callsignId, { ...form.value, version: version.value }),
    )
    success.value = '基本资料已保存。'
  } catch (error) {
    await fail(error, true)
  } finally {
    saving.value = false
  }
}

async function retryAudit() {
  if (
    saving.value ||
    reading.value ||
    mapEditing.value ||
    !props.instance.permissions.p01AuditRecovery
  )
    return
  saving.value = true
  success.value = ''
  try {
    accept(await api.retryInstanceAudit(props.instance.callsignId))
    errors.value = []
    success.value = '审计已补记。'
  } catch (error) {
    await fail(error, true)
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <div class="qsl-max-w-5xl qsl-space-y-4">
    <AuditPendingNotice
      :pending="instance.auditPending"
      :retrying="saving"
      :can-retry="instance.permissions.p01AuditRecovery"
      @retry="retryAudit"
    />
    <div v-if="errors.length" ref="errorElement" tabindex="-1">
      <VAlert :closable="false" type="error" title="请核对保存结果" role="alert">
        <template #description
          ><ul class="qsl-list-disc qsl-pl-4">
            <li v-for="error in errors" :key="error">{{ error }}</li>
          </ul></template
        >
        <template #actions
          ><VButton :loading="reading" :disabled="saving || reading || mapEditing" @click="reload"
            >重新读取并核对</VButton
          ></template
        >
      </VAlert>
    </div>
    <VAlert v-if="success" :closable="false" type="success" :title="success" role="status" />
    <template v-if="!instance.permissions.p01Operate">
      <VAlert
        :closable="false"
        type="info"
        title="当前业务无操作权限"
        description="可以查看资料，不能修改。"
      />
      <VCard title="基本资料"><CallsignSummary :instance="instance" /></VCard>
    </template>
    <form v-else class="qsl-space-y-4" novalidate @submit.prevent="save">
      <VCard title="呼号资料">
        <fieldset
          :disabled="saving || reading || mapEditing || instance.auditPending"
          class="qsl-grid qsl-grid-cols-1 qsl-gap-x-6 qsl-gap-y-4 sm:qsl-grid-cols-2"
        >
          <FormKit
            v-model="form.callsign"
            type="text"
            label="主呼号 *"
            input-class="qsl-uppercase"
            required
            maxlength="64"
            :delay="0"
            outer-class="!qsl-py-0"
            help="仅填写主呼号，不包含 /P、/MM 等实际通联后缀。"
          />
          <FormKit
            v-model="form.grid"
            maxlength="8"
            type="text"
            label="所在网格"
            :delay="0"
            outer-class="!qsl-py-0"
            placeholder="未知可留空"
          />
        </fieldset>
      </VCard>
      <VCard v-for="section in profileAddressSections" :key="section.id" :title="section.title">
        <fieldset
          :disabled="saving || reading || mapEditing || instance.auditPending"
          class="qsl-grid qsl-grid-cols-1 qsl-gap-x-6 qsl-gap-y-4 sm:qsl-grid-cols-2"
        >
          <FormKit
            v-model="form[section.recipient]"
            maxlength="200"
            type="text"
            label="收件人"
            :delay="0"
            outer-class="!qsl-py-0"
          />
          <FormKit
            v-model="form[section.country]"
            maxlength="200"
            type="text"
            label="国家或地区"
            :delay="0"
            outer-class="!qsl-py-0"
          />
          <div class="sm:qsl-col-span-2">
            <FormKit
              v-model="form[section.address]"
              maxlength="2000"
              type="textarea"
              label="通信地址"
              :delay="0"
              outer-class="!qsl-py-0"
              help="与架台位置分开保存，不自动写入通联记录。"
            />
          </div>
          <FormKit
            v-model="form[section.postalCode]"
            maxlength="32"
            type="text"
            label="邮政编码"
            :delay="0"
            outer-class="!qsl-py-0"
          />
          <FormKit
            v-model="form[section.phone]"
            maxlength="64"
            type="tel"
            label="联系电话"
            :delay="0"
            outer-class="!qsl-py-0"
          />
          <FormKit
            v-model="form[section.email]"
            maxlength="320"
            type="email"
            label="电子邮箱"
            :delay="0"
            outer-class="!qsl-py-0"
          />
        </fieldset>
      </VCard>
      <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-gap-3">
        <VButton
          type="secondary"
          :loading="saving"
          :disabled="saving || reading || mapEditing || !dirty || instance.auditPending"
          @click="save"
          >保存资料</VButton
        >
        <VButton
          :disabled="saving || reading || mapEditing"
          :route="{ name: 'QslCallsignOverview', query: { callsignId: instance.callsignId } }"
          >返回呼号总览</VButton
        >
      </div>
    </form>
    <VCard title="网格地图">
      <div class="qsl-space-y-3">
        <a
          :href="mapLink"
          target="_blank"
          rel="noopener noreferrer"
          class="qsl-break-all qsl-text-sm qsl-text-blue-600"
          >{{ mapLink }}</a
        >
        <p class="qsl-text-sm qsl-text-gray-600">
          地图使用本呼号基本资料中的所在网格标记本站。通联统计仅展示四位网格，不公开通信地址及备注。
        </p>
        <VButton :disabled="dirty || saving || reading || mapEditing" @click="openMapSettings"
          >地图设置</VButton
        >
        <VButton v-if="dirty" :disabled="saving || reading || mapEditing" @click="reload"
          >重新读取已保存资料</VButton
        >
        <p v-if="dirty" class="qsl-text-sm qsl-text-gray-500">
          请先保存或放弃基本资料修改，再编辑地图设置。
        </p>
      </div>
    </VCard>
    <GridMapSettingsDialog
      v-if="mapEditing"
      :key="instance.callsignId"
      :callsign-id="instance.callsignId"
      @close="closeMapSettings"
      @access-denied="emit('access-denied', $event)"
    />
  </div>
</template>
