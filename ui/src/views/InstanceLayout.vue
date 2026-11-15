<script setup lang="ts">
import { IconBookRead, IconTeam, VAlert, VButton, VEmpty, VPageHeader } from '@halo-dev/components'
import { computed, onMounted, watch } from 'vue'
import { RouterView, useRoute, useRouter } from 'vue-router'
import { api, type CallsignInstance, type RequestFailure } from '../api'
import { cardApi } from '../card-api'
import RequestState from '../components/RequestState.vue'
import PageHeaderContext from '../components/PageHeaderContext.vue'
import { useScopedRequest } from '../use-scoped-request'
import { auditContextRouteKey } from '../audit-query'
import { useInstanceRouteScope } from '../use-instance-route-scope'
import { provideHeaderActivity } from '../use-header-activity'

const props = defineProps<{ module: 'contacts' | 'callsign' | 'cards' }>()
const route = useRoute()
const modules = {
  contacts: { title: '通联业务' },
  callsign: { title: '呼号管理' },
  cards: { title: '卡片管理' },
}
const moduleTitle = computed(() => modules[props.module].title)
const headerActivity = provideHeaderActivity()
const router = useRouter()
const callsignId = computed(() =>
  typeof route.query.callsignId === 'string' ? route.query.callsignId : '',
)
const instances = useScopedRequest<Awaited<ReturnType<typeof api.instances>>>()
const current = useScopedRequest<CallsignInstance>()
const scope = useInstanceRouteScope(computed(() => current.data.value?.callsignId))
const loadInstances = () =>
  instances.run(props.module === 'cards' ? cardApi.instances : api.instances)
const loadCurrent = () => {
  if (scope.normalizing.value) return
  return callsignId.value
    ? current.run(() =>
        props.module === 'cards'
          ? cardApi.context(callsignId.value)
          : api.instance(callsignId.value),
      )
    : current.clear()
}
const reloadScope = () => Promise.all([loadInstances(), loadCurrent()])
onMounted(loadInstances)
watch(() => props.module, reloadScope)
watch([() => auditContextRouteKey(route), scope.normalizing], loadCurrent, {
  immediate: true,
  flush: 'sync',
})

function shortInstanceId(instance: CallsignInstance) {
  const peers =
    instances.data.value?.items.filter(
      (item) => item.callsign === instance.callsign && item.callsignId !== instance.callsignId,
    ) ?? []
  let length = Math.min(8, instance.callsignId.length)
  while (
    length < instance.callsignId.length &&
    peers.some((item) => item.callsignId.slice(-length) === instance.callsignId.slice(-length))
  ) {
    length++
  }
  return instance.callsignId.slice(-length)
}

async function selectInstance(event: Event) {
  const select = event.target as HTMLSelectElement
  const nextId = select.value
  // Resource identifiers belong to their original instance; switching leaves their detail page.
  const listRoute = route.params.applicationId
    ? 'QslApplications'
    : route.params.receivedId
      ? 'QslReceivedItems'
      : route.params.activityId
        ? 'QslActivities'
        : route.params.exchangeId
          ? 'QslEyeballExchanges'
          : route.params.qsoId
            ? 'QslQsoRecords'
            : route.name === 'QslQsoImports' ||
                route.name === 'QslQsoImportDetail' ||
                route.name === 'QslQsoImportEntryReview'
              ? 'QslQsoImports'
              : route.name === 'QslQsoFillDetail'
                ? 'QslQsoFills'
                : route.name === 'QslCardBuildDetail'
                  ? 'QslCardBuilds'
                  : route.params.cardId
                    ? 'QslCardRecords'
                    : route.params.parcelId
                      ? 'QslParcels'
                      : route.params.designId
                        ? 'QslStock'
                        : undefined
  await router.push(
    listRoute
      ? { name: listRoute, query: { callsignId: nextId } }
      : { path: route.path, query: { callsignId: nextId } },
  )
  select.value = callsignId.value
}

function instanceUpdated(instance: CallsignInstance) {
  if (instance.callsignId !== callsignId.value) return
  current.data.value = instance
  if (instances.data.value) {
    instances.data.value = {
      ...instances.data.value,
      items: instances.data.value.items.map((item) =>
        item.callsignId === instance.callsignId ? instance : item,
      ),
    }
  }
}

function accessDenied(failure: RequestFailure) {
  current.clear()
  instances.clear()
  current.failure.value = failure
}
</script>

<template>
  <section class="qsl-min-w-0">
    <VPageHeader :title="String(route.meta.title || moduleTitle)">
      <template #icon><IconBookRead v-if="module === 'contacts'" /><IconTeam v-else /></template>
      <template #actions>
        <PageHeaderContext>
          <template #activity>
            <VButton
              v-if="route.name === 'QslQsoCreate' && headerActivity"
              :title="headerActivity.label"
              :disabled="headerActivity.disabled"
              @click="headerActivity.onSelect"
              ><span class="qsl-block qsl-max-w-48 qsl-truncate"
                >活动模板：{{ headerActivity.label }}</span
              ></VButton
            >
          </template>
          <template #callsign>
            <label
              v-if="instances.data.value?.items.length"
              class="qsl-flex qsl-min-w-0 qsl-items-center qsl-gap-2"
            >
              <span class="qsl-shrink-0 qsl-text-xs qsl-text-gray-500">当前呼号</span>
              <!-- Keep the native control so a cancelled navigation restores the displayed selection. -->
              <select
                :value="callsignId"
                :title="callsignId"
                class="qsl-h-9 qsl-min-w-0 qsl-max-w-xs qsl-rounded qsl-border qsl-border-gray-300 qsl-bg-white qsl-px-3 qsl-text-sm qsl-text-gray-700 focus:qsl-border-gray-500 focus:qsl-outline-none"
                @change="selectInstance"
              >
                <option disabled value="">请选择实例</option>
                <option
                  v-if="
                    callsignId &&
                    !instances.data.value.items.some((item) => item.callsignId === callsignId)
                  "
                  :value="callsignId"
                >
                  所请求的实例：{{ callsignId.slice(-8) }}
                </option>
                <option
                  v-for="instance in instances.data.value.items"
                  :key="instance.callsignId"
                  :value="instance.callsignId"
                  :title="instance.callsignId"
                >
                  {{ instance.callsign }} · {{ shortInstanceId(instance) }}
                </option>
              </select>
            </label>
            <span v-else class="qsl-text-xs qsl-text-gray-500">
              当前呼号：{{
                instances.loading.value
                  ? '加载中'
                  : instances.failure.value || current.failure.value
                    ? '读取失败'
                    : '暂无可选实例'
              }}
            </span>
          </template>
        </PageHeaderContext>
      </template>
    </VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <RequestState
        :loading="instances.loading.value"
        :failure="instances.failure.value"
        @retry="reloadScope"
      />
      <template v-if="instances.data.value">
        <VEmpty
          v-if="!instances.data.value.items.length"
          title="尚无可访问的呼号实例"
          :message="
            instances.data.value.canCreate
              ? '创建我方呼号后即可开始录入通联。'
              : '请联系呼号管理员。'
          "
        >
          <template v-if="instances.data.value.canCreate" #actions>
            <VButton :route="{ name: 'QslInstanceManagement' }">前往实例管理创建我方呼号</VButton>
          </template>
        </VEmpty>
      </template>
      <RequestState v-if="scope.normalizing.value" :loading="true" />
      <div v-else-if="scope.failure.value" class="qsl-space-y-3">
        <VAlert
          :closable="false"
          type="error"
          title="页面切换未完成"
          :description="scope.failure.value"
        />
        <VButton size="sm" @click="scope.retry">重新进入当前呼号</VButton>
      </div>
      <template v-else-if="callsignId">
        <RequestState
          :loading="current.loading.value"
          :failure="current.failure.value"
          @retry="reloadScope"
        />
        <template v-if="current.data.value && instances.data.value">
          <VAlert
            v-if="current.data.value.blocked"
            :closable="false"
            type="warning"
            :title="
              module === 'cards'
                ? '此实例已封锁，已有卡片按当前授权续办'
                : '此实例已封锁，当前仅可查看'
            "
            :description="
              module === 'cards'
                ? '新建卡片、库存及新增来源业务仍暂停。已保存卡片的制卡、更正、退回、释放和寄送按服务端返回的当前续办权限办理。'
                : '此模块业务写入已暂停。已有卡片可在卡片管理中按当前有效授权完整续办，原收件确认链接继续有效；已撤销或失效的共享授权不会恢复。可由超管在实例管理中解封。'
            "
          />
          <p
            v-if="
              !(
                current.data.value.permissions.p01Operate ||
                current.data.value.permissions.p02Operate ||
                current.data.value.permissions.p03Operate ||
                (module === 'cards' && current.data.value.permissions.canContinueCards)
              )
            "
            class="qsl-text-xs qsl-text-gray-500"
          >
            当前仅可查看
          </p>
          <RouterView v-slot="{ Component }">
            <component
              :is="Component"
              :key="`${callsignId}:${route.path}`"
              :instance="current.data.value"
              @instance-updated="instanceUpdated"
              @access-denied="accessDenied"
            />
          </RouterView>
        </template>
      </template>
      <VEmpty
        v-else-if="instances.data.value?.items.length"
        title="先选择呼号实例"
        message="请选择本次办理业务的实例。相同呼号的不同实例拥有各自独立的记录。"
      />
    </div>
  </section>
</template>
