<script setup lang="ts">
import HeaderSearchField from './HeaderSearchField.vue'
import { Dialog, Toast, VAlert, VButton, VCard } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import {
  equipmentLabels,
  referenceApi,
  type EquipmentProposal,
  type EquipmentModel,
} from '../reference-api'
import { writeFailure } from '../request-failure'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import EquipmentFields, { type EquipmentForm } from './EquipmentFields.vue'
import AuditPendingNotice from './AuditPendingNotice.vue'
import ListCardHeader from './ListCardHeader.vue'
import ListPagination from './ListPagination.vue'
import RequestState from './RequestState.vue'
const props = defineProps<{
  proposal: EquipmentProposal
  readCurrent: () => Promise<EquipmentProposal | undefined>
}>()
const emit = defineEmits<{ close: [] }>()
const item = ref(props.proposal)
const busy = ref(false)
const denied = ref(false)
const stale = ref(false)
const error = ref('')
const statusLabels = {
  PENDING: '待整理',
  IGNORED: '已忽略',
  LINKED: '已归入正式型号',
  APPROVED: '已采纳为正式型号',
}
const nameFitsEnglishField = /^[ -~]+$/.test(item.value.name)
const form = ref<EquipmentForm>({
  category: item.value.category,
  brand: null,
  model: nameFitsEnglishField ? item.value.name : '',
  chineseName: nameFitsEnglishField ? '' : item.value.name,
  aliases: '',
  ratedPower: '',
  source: '',
})
const baseline = ref(JSON.stringify(form.value))
const dirty = computed(() => JSON.stringify(form.value) !== baseline.value)
const disabled = computed(
  () => busy.value || stale.value || item.value.auditPending || item.value.status !== 'PENDING',
)
const models = useScopedRequest<Awaited<ReturnType<typeof referenceApi.equipment>>>()
watch(models.failure, (failure) => {
  if (failure?.forbidden) {
    error.value = failure.message
    denied.value = true
    models.clear()
  }
})
const query = ref('')
const page = ref(1)
const modelId = ref('')
useUnsavedForm(dirty, busy)
const loadModels = () =>
  models.run(() =>
    referenceApi.equipment({
      query: query.value,
      category: item.value.category,
      deleted: false,
      page: page.value,
      size: 20,
    }),
  )
function searchModels() {
  page.value = 1
  modelId.value = ''
  void loadModels()
}
function changeModelsPage(value: number) {
  page.value = value
  modelId.value = ''
  void loadModels()
}
async function perform(action: () => Promise<EquipmentProposal | EquipmentModel>, adopted = false) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    const result = await action()
    baseline.value = JSON.stringify(form.value)
    if (adopted) {
      Toast.success('已采纳为正式型号；旧通联与呼号曾用资料不变。')
      emit('close')
    } else item.value = result as EquipmentProposal
  } catch (cause) {
    const failure = writeFailure(cause)
    error.value = failure.message
    if (failure.forbidden) {
      denied.value = true
      models.clear()
    }
    if (failure.status === 409) {
      error.value += ' 已重新读取当前页，请核对后再操作；输入仍保留。'
      try {
        const current = await props.readCurrent()
        if (current) item.value = current
        else {
          stale.value = true
          error.value += ' 此记录已移出当前结果，请返回列表核对。'
        }
      } catch (readCause) {
        stale.value = true
        const readFailure = writeFailure(readCause)
        error.value += ` 重新读取失败：${readFailure.message}`
        if (readFailure.forbidden) {
          denied.value = true
          models.clear()
        }
      }
    }
  } finally {
    busy.value = false
  }
}
function adopt() {
  if (disabled.value || !form.value.model.trim()) return
  Dialog.warning({
    title: '采纳为正式型号？',
    description: `将 ${item.value.name} 整理为 ${form.value.model}。本操作不回溯补充任何旧QSO或呼号曾用资料。`,
    confirmText: '采纳型号',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () =>
      perform(
        () =>
          referenceApi.adoptProposal(item.value.id, {
            version: item.value.version,
            category: item.value.category,
            brand: form.value.brand || null,
            model: form.value.model,
            chineseName: form.value.chineseName.trim() || null,
            aliases: form.value.aliases
              .split('\n')
              .map((value) => value.trim())
              .filter(Boolean),
            ratedPower: form.value.ratedPower || null,
            source: form.value.source || null,
          }),
        true,
      ),
  })
}
function link() {
  if (!modelId.value || disabled.value) return
  const target = models.data.value?.items.find((model) => model.id === modelId.value)
  if (!target) return
  Dialog.warning({
    title: '归入已有正式型号？',
    description: `将 ${item.value.name} 归入 ${target.displayName}。旧通联和呼号曾用资料不变。`,
    confirmText: '确认归入',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () =>
      perform(() => referenceApi.linkProposal(item.value.id, item.value.version, target.id)),
  })
}
function state() {
  const ignored = item.value.status === 'PENDING'
  Dialog.warning({
    title: ignored ? '忽略待整理名称？' : '恢复为待整理？',
    description: `${item.value.name}：${ignored ? '保留记录并退出待整理列表，不改变原通联。' : '重新进入待整理列表，等待人工处理。'}`,
    confirmText: ignored ? '忽略' : '恢复待整理',
    confirmType: ignored ? 'danger' : 'primary',
    cancelText: '取消',
    showCancel: true,
    onConfirm: () =>
      perform(() => referenceApi.proposalState(item.value.id, item.value.version, ignored)),
  })
}
function close() {
  if (dirty.value)
    Dialog.warning({
      title: '放弃未保存的整理资料？',
      description: '返回列表将放弃本次整理输入。',
      confirmText: '放弃并返回',
      cancelText: '继续填写',
      showCancel: true,
      onConfirm: () => {
        baseline.value = JSON.stringify(form.value)
        emit('close')
      },
    })
  else emit('close')
}
</script>
<template>
  <div class="qsl-space-y-4">
    <VAlert
      v-if="error"
      :closable="false"
      type="error"
      :title="denied ? '无权访问' : '请核对处理结果'"
      :description="error"
    />
    <template v-if="!denied"
      ><AuditPendingNotice
        :pending="item.auditPending"
        :retrying="busy"
        :can-retry="!busy"
        @retry="perform(() => referenceApi.retryProposalAudit(item.id))"
      />
      <VCard :title="item.name"
        ><p class="qsl-mb-4 qsl-text-sm">
          {{ equipmentLabels[item.category] }} · {{ statusLabels[item.status] }}
        </p>
        <template v-if="item.status === 'PENDING'"
          ><form class="qsl-max-w-3xl qsl-space-y-4" @submit.prevent="adopt">
            <EquipmentFields v-model="form" :disabled="disabled" category-locked /><VButton
              type="secondary"
              :disabled="disabled || !form.model.trim()"
              @click="adopt"
              >采纳为正式型号</VButton
            >
          </form></template
        ><VButton
          v-if="item.status === 'PENDING' || item.status === 'IGNORED'"
          :type="item.status === 'PENDING' ? 'danger' : 'default'"
          class="qsl-mt-4"
          :disabled="busy || stale || item.auditPending"
          @click="state"
          >{{ item.status === 'PENDING' ? '忽略此名称' : '恢复为待整理' }}</VButton
        ><VButton
          v-if="item.linkedModelId"
          class="qsl-mt-4"
          :route="{ name: 'QslEquipmentModelDetail', params: { modelId: item.linkedModelId } }"
          >查看正式型号</VButton
        ></VCard
      >
      <VCard v-if="item.status === 'PENDING'">
        <template #header>
          <ListCardHeader title="归入已有正式型号">
            <form class="qsl-list-toolbar" @submit.prevent="searchModels">
              <HeaderSearchField v-model="query" label="品牌、型号或别名" />
              <VButton :disabled="disabled" @click="searchModels">查询型号</VButton>
            </form>
          </ListCardHeader>
        </template>
        <p class="qsl-mb-3 qsl-text-xs qsl-text-gray-500">
          只显示同类别的有效正式型号，分页查询后准确选择。
        </p>
        <RequestState
          :loading="models.loading.value"
          :failure="models.failure.value"
          @retry="loadModels"
        /><template v-if="models.data.value"
          ><p v-if="!models.data.value.items.length" class="qsl-my-4 qsl-text-sm">
            没有匹配的正式型号。
          </p>
          <label
            v-for="model in models.data.value.items"
            :key="model.id"
            class="qsl-my-3 qsl-flex qsl-items-center qsl-gap-2 qsl-text-sm"
            ><input
              v-model="modelId"
              type="radio"
              name="formal-model"
              :value="model.id"
              :disabled="disabled"
            />{{ model.displayName }}</label
          ><ListPagination
            :page="page"
            :size="models.data.value.size"
            :total="models.data.value.total"
            :disabled="disabled"
            @change="changeModelsPage"
          /><VButton
            class="qsl-mt-4"
            type="secondary"
            :disabled="disabled || !modelId"
            @click="link"
            >归入选中型号</VButton
          ></template
        ></VCard
      ></template
    >
    <VButton :disabled="busy" @click="close">返回待整理列表</VButton>
  </div>
</template>
