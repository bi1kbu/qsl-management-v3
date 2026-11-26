<script setup lang="ts">
import { VAlert, VButton, VCard, VEmpty } from '@halo-dev/components'
import { computed, onMounted, ref, shallowRef, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  api,
  writeFailure,
  type CallsignInstance,
  type Qso,
  type QsoPage,
  type RequestFailure,
} from '../api'
import {
  eqslDeliveryApi,
  eqslTaskLabels,
  type EqslPage,
  type EqslTask,
  type EqslPrepareInput,
} from '../eqsl-delivery-api'
import { qsoQueryApi } from '../qso-query-api'
import { qsoFiltersFromQuery, qsoRequest } from '../qso-query'
import { useScopedRequest } from '../use-scoped-request'
import { useUnsavedForm } from '../use-unsaved-form'
import { createSubmission } from '../submission'
import { commandMustKeepOriginal } from '../received-card-api'
import { displayInstant, displayQsoTime, displayTimeText } from '../time-display'
import { useTimeDisplay } from '../use-time-display'
import EqslSendTemplatePicker from '../components/EqslSendTemplatePicker.vue'
import EqslRecipientInput from '../components/EqslRecipientInput.vue'
import HeaderSearchField from '../components/HeaderSearchField.vue'
import ListCardHeader from '../components/ListCardHeader.vue'
import ListPagination from '../components/ListPagination.vue'
import QsoTable from '../components/QsoTable.vue'
import RequestState from '../components/RequestState.vue'

const props = defineProps<{ instance: CallsignInstance }>()
const emit = defineEmits<{ 'access-denied': [failure: RequestFailure] }>()
const route = useRoute()
const router = useRouter()
const { timeZone } = useTimeDisplay()
const canRead = computed(
  () =>
    props.instance.permissions.p03Operate ||
    props.instance.permissions.p03Manage ||
    props.instance.permissions.canContinueCards ||
    props.instance.permissions.canManageExistingCards,
)
const canCreate = computed(
  () =>
    (props.instance.permissions.p03Operate || props.instance.permissions.p03Manage) &&
    !props.instance.blocked,
)
const qsos = useScopedRequest<QsoPage>()
const requested = useScopedRequest<Qso>()
const tasks = useScopedRequest<EqslPage<EqslTask>>()
const qsoPage = ref(1)
const taskPage = ref(1)
const keyword = ref('')
const applied = ref('')
const selected = ref<{ qso: Qso; address: string; confirmed: boolean }[]>([])
const imageTemplate = ref<{ id: string; name: string }>()
const mailTemplate = ref<{ id: string; name: string }>()
const picker = ref<'image' | 'mail'>()
const busy = ref(false)
const finished = ref(false)
const error = ref('')
const pending = shallowRef<EqslPrepareInput>()
const uncertain = ref(false)
const submission = createSubmission()
const locked = computed(() => !canCreate.value || busy.value || Boolean(pending.value))
const dirty = computed(
  () =>
    !finished.value &&
    Boolean(selected.value.length || imageTemplate.value || mailTemplate.value || pending.value),
)
const canPrepare = computed(
  () =>
    canCreate.value &&
    !busy.value &&
    (Boolean(pending.value) ||
      (Boolean(imageTemplate.value && mailTemplate.value) &&
        selected.value.length > 0 &&
        selected.value.every((item) => item.confirmed && item.address.trim()))),
)
useUnsavedForm(dirty, busy)
const loadQsos = () =>
  canCreate.value
    ? qsos.run(() =>
        qsoQueryApi.list(
          props.instance.callsignId,
          qsoRequest({ ...qsoFiltersFromQuery({}), keyword: applied.value }, qsoPage.value),
        ),
      )
    : qsos.clear()
const loadTasks = () =>
  canRead.value
    ? tasks.run(() => eqslDeliveryApi.tasks(props.instance.callsignId, taskPage.value))
    : tasks.clear()
watch(qsoPage, loadQsos)
watch(taskPage, loadTasks)
watch([qsos.failure, requested.failure, tasks.failure], (failures) => {
  for (const failure of failures) if (failure?.forbidden) emit('access-denied', failure)
})
onMounted(async () => {
  if (!canRead.value) return
  await Promise.all([loadQsos(), loadTasks()])
  if (canCreate.value && typeof route.query.qsoId === 'string') {
    const value = await requested.run(() =>
      api.qso(props.instance.callsignId, String(route.query.qsoId)),
    )
    if (value) selected.value = [{ qso: value, address: '', confirmed: false }]
  }
})
function search() {
  applied.value = keyword.value
  if (qsoPage.value !== 1) qsoPage.value = 1
  else void loadQsos()
}
function selectQso(id: string, checked: boolean) {
  if (locked.value) return
  if (!checked) {
    selected.value = selected.value.filter((item) => item.qso.qsoId !== id)
    return
  }
  if (selected.value.some((item) => item.qso.qsoId === id)) return
  if (selected.value.length >= 100) {
    error.value = '每批最多选择 100 条通联。'
    return
  }
  const qso = qsos.data.value?.items.find((item) => item.qsoId === id)
  if (qso) selected.value.push({ qso, address: '', confirmed: false })
}
function chooseTemplate(value: { id: string; name: string }) {
  if (locked.value) return
  if (picker.value === 'image') imageTemplate.value = value
  else mailTemplate.value = value
  picker.value = undefined
}
function changeAddress(index: number, value: string) {
  if (locked.value) return
  const item = selected.value[index]
  if (item) {
    item.address = value
    item.confirmed = false
  }
}
async function prepare() {
  if (!canPrepare.value) return
  busy.value = true
  error.value = ''
  try {
    if (!pending.value) {
      const body = {
        imageTemplateId: imageTemplate.value!.id,
        mailTemplateId: mailTemplate.value!.id,
        items: selected.value.map((item) => ({
          qsoId: item.qso.qsoId,
          recipientAddress: item.address,
        })),
      }
      pending.value = { ...body, requestId: submission.forBody(body) }
    }
    const result = await eqslDeliveryApi.prepare(props.instance.callsignId, pending.value)
    finished.value = true
    pending.value = undefined
    uncertain.value = false
    busy.value = false
    await router.push({
      name: 'QslEqslTask',
      params: { taskId: result.taskId },
      query: { callsignId: props.instance.callsignId },
    })
  } catch (cause) {
    const failure = writeFailure(cause)
    uncertain.value = commandMustKeepOriginal(uncertain.value, failure.status)
    if (!uncertain.value) {
      pending.value = undefined
      submission.reset()
    }
    error.value = failure.message
    if (failure.forbidden && !uncertain.value) emit('access-denied', failure)
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <div class="qsl-space-y-4">
    <VAlert v-if="!canRead" :closable="false" type="info" title="当前无电子卡使用权限" />
    <template v-else>
      <VAlert
        v-if="error"
        :closable="false"
        type="error"
        title="未能完成操作"
        :description="error"
      />
      <VAlert
        v-if="pending"
        :closable="false"
        type="warning"
        title="任务创建结果尚未确认"
        description="已冻结原请求。重试将核对同一任务，不会按修改后的内容另建任务。"
      />
      <VAlert
        v-if="instance.blocked"
        :closable="false"
        type="warning"
        title="当前实例已封锁，不能新制卡"
        description="已有电子卡和任务可按服务端允许的动作续办。"
      />
      <VCard v-if="canCreate" :body-class="['!qsl-p-0']">
        <template #header
          ><ListCardHeader title="选择发卡通联">
            <form class="qsl-list-toolbar" @submit.prevent="search">
              <HeaderSearchField
                v-model="keyword"
                label="搜索通联"
                placeholder="搜索对方呼号、模式或地点"
              /><VButton @click="search">查询通联</VButton>
            </form>
          </ListCardHeader></template
        >
        <RequestState
          :loading="qsos.loading.value || requested.loading.value"
          :failure="qsos.failure.value || requested.failure.value"
          @retry="loadQsos"
        />
        <template v-if="qsos.data.value">
          <VEmpty
            v-if="!qsos.data.value.items.length"
            title="没有符合条件的通联"
            message="请调整查询条件。"
          />
          <QsoTable
            v-else
            :items="qsos.data.value.items"
            :page="qsoPage"
            :selected-ids="locked ? undefined : selected.map((item) => item.qso.qsoId)"
            @select="selectQso"
          />
        </template>
        <template v-if="qsos.data.value" #footer
          ><ListPagination
            :page="qsoPage"
            :size="qsos.data.value.size"
            :total="qsos.data.value.total"
            @change="(value) => (qsoPage = value)"
        /></template>
      </VCard>
      <VCard v-if="canCreate || pending" title="模板与逐条收件人">
        <div class="qsl-space-y-4">
          <div class="qsl-flex qsl-flex-wrap qsl-gap-3">
            <VButton :disabled="locked" @click="picker = picker === 'image' ? undefined : 'image'"
              >卡图模板：{{ imageTemplate?.name || '请选择' }}</VButton
            >
            <VButton :disabled="locked" @click="picker = picker === 'mail' ? undefined : 'mail'"
              >邮件模板：{{ mailTemplate?.name || '请选择' }}</VButton
            >
          </div>
          <EqslSendTemplatePicker
            v-if="picker"
            :key="picker"
            :callsign-id="instance.callsignId"
            :kind="picker"
            :disabled="locked"
            @select="chooseTemplate"
            @access-denied="(failure) => emit('access-denied', failure)"
          />
          <p class="qsl-text-sm qsl-text-gray-600">
            已选 {{ selected.length }} / 100 条。每卡一封邮件，请分别指定并核对收件邮箱。
          </p>
          <ol class="qsl-divide-y qsl-divide-gray-100">
            <li
              v-for="(item, index) in selected"
              :key="item.qso.qsoId"
              class="qsl-space-y-2 qsl-py-3"
            >
              <div class="qsl-flex qsl-flex-wrap qsl-items-center qsl-justify-between qsl-gap-2">
                <strong class="qsl-text-sm"
                  >{{ index + 1 }}. {{ item.qso.stationCallsign || '我方呼号未知' }} →
                  {{ item.qso.call || '对方呼号未知' }} ·
                  {{
                    displayTimeText(displayQsoTime(item.qso.qsoDate, item.qso.timeOn, timeZone))
                  }}</strong
                >
                <VButton size="sm" :disabled="locked" @click="selectQso(item.qso.qsoId, false)"
                  >移除选择</VButton
                >
              </div>
              <EqslRecipientInput
                :callsign-id="instance.callsignId"
                :callsign="item.qso.call"
                :model-value="item.address"
                :disabled="locked"
                @update:model-value="(value) => changeAddress(index, value)"
                @access-denied="(failure) => emit('access-denied', failure)"
              />
              <FormKit
                v-model="item.confirmed"
                type="checkbox"
                label="已核对本条收件邮箱"
                :disabled="locked || !item.address.trim()"
              />
            </li>
          </ol>
          <VButton type="secondary" :disabled="!canPrepare" :loading="busy" @click="prepare">{{
            pending ? '核对并重试原任务' : '生成待确认任务'
          }}</VButton>
          <p class="qsl-text-xs qsl-text-gray-500">
            下一页核对冻结的卡图、邮件文字与收件人。确认后连续制卡并发送。
          </p>
        </div>
      </VCard>
      <VCard :body-class="['!qsl-p-0']">
        <template #header
          ><ListCardHeader title="持久发卡任务"
            ><div class="qsl-list-toolbar">
              <VButton @click="loadTasks">刷新任务</VButton>
            </div></ListCardHeader
          ></template
        >
        <RequestState
          :loading="tasks.loading.value"
          :failure="tasks.failure.value"
          @retry="loadTasks"
        />
        <template v-if="tasks.data.value">
          <VEmpty
            v-if="!tasks.data.value.items.length"
            title="暂无发卡任务"
            message="选择通联、模板并逐条确认邮箱后建立任务。"
          />
          <ul v-else class="qsl-divide-y qsl-divide-gray-100">
            <li v-for="task in tasks.data.value.items" :key="task.taskId" class="qsl-list-row">
              <div class="qsl-min-w-0 qsl-flex-1 qsl-text-sm">
                <strong>{{ eqslTaskLabels[task.state] }} · {{ task.counts.total }} 项</strong>
                <p class="qsl-text-xs qsl-text-gray-500">
                  {{ task.createdBy }} ·
                  {{ displayTimeText(displayInstant(task.createdAt, timeZone)) }}
                </p>
                <p v-if="task.reason" class="qsl-break-words">{{ task.reason }}</p>
              </div>
              <VButton
                :route="{
                  name: 'QslEqslTask',
                  params: { taskId: task.taskId },
                  query: { callsignId: instance.callsignId },
                }"
                >查看与续办</VButton
              >
            </li>
          </ul>
        </template>
        <template v-if="tasks.data.value" #footer
          ><ListPagination
            :page="taskPage"
            :size="tasks.data.value.size"
            :total="tasks.data.value.total"
            @change="(value) => (taskPage = value)"
        /></template>
      </VCard>
    </template>
  </div>
</template>
