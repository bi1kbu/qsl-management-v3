<script setup lang="ts">
import { IconBookRead, IconTeam, VAlert, VButton, VEmpty, VPageHeader } from '@halo-dev/components'
import { computed, onMounted, watch } from 'vue'
import { RouterLink, RouterView, useRoute, useRouter } from 'vue-router'
import { api, type CallsignInstance, type RequestFailure } from '../api'
import RequestState from '../components/RequestState.vue'
import TimeDisplaySwitch from '../components/TimeDisplaySwitch.vue'
import { displayInstant, displayTimeText } from '../time-display'
import { useScopedRequest } from '../use-scoped-request'
import { useInstanceRouteScope } from '../use-instance-route-scope'
import { useTimeDisplay } from '../use-time-display'

const props = defineProps<{ module: 'contacts' | 'callsign' | 'cards' }>()
const route = useRoute()
const modules = {
  contacts: { title: '通联业务', overview: 'QslContactsOverview' },
  callsign: { title: '呼号管理', overview: 'QslCallsignOverview' },
  cards: { title: '卡片管理', overview: 'QslCardsOverview' },
}
const moduleTitle = computed(() => modules[props.module].title)
const overviewRoute = computed(() => modules[props.module].overview)
const { timeZone } = useTimeDisplay()
const router = useRouter()
const callsignId = computed(() =>
  typeof route.query.callsignId === 'string' ? route.query.callsignId : '',
)
const instances = useScopedRequest<Awaited<ReturnType<typeof api.instances>>>()
const current = useScopedRequest<CallsignInstance>()
const loadInstances = () => instances.run(api.instances)
const loadCurrent = () =>
  callsignId.value ? current.run(() => api.instance(callsignId.value)) : current.clear()
const reloadScope = () => Promise.all([loadInstances(), loadCurrent()])
onMounted(loadInstances)
watch(() => route.fullPath, loadCurrent, { immediate: true, flush: 'sync' })

useInstanceRouteScope(computed(() => Boolean(current.data.value)))

async function selectInstance(event: Event) {
  const select = event.target as HTMLSelectElement
  const nextId = select.value
  // Resource identifiers belong to their original instance; switching leaves their detail page.
  const listRoute = route.params.receivedId
    ? 'QslReceivedItems'
    : route.params.activityId
      ? 'QslActivities'
      : route.params.exchangeId
        ? 'QslEyeballExchanges'
        : route.params.qsoId
          ? 'QslQsoRecords'
          : route.name === 'QslQsoImports' || route.name === 'QslQsoImportDetail'
            ? 'QslQsoImports'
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
    </VPageHeader>
    <div class="qsl-space-y-4 qsl-p-4">
      <TimeDisplaySwitch />
      <RequestState
        :loading="instances.loading.value"
        :failure="instances.failure.value"
        @retry="reloadScope"
      />
      <template v-if="instances.data.value">
        <label v-if="instances.data.value.items.length" class="qsl-block qsl-max-w-3xl">
          <span class="qsl-mb-2 qsl-block qsl-text-sm qsl-font-medium qsl-text-gray-700"
            >当前呼号实例</span
          >
          <!-- Keep the native control so a cancelled navigation restores the displayed selection. -->
          <select
            :value="callsignId"
            class="qsl-h-9 qsl-w-full qsl-min-w-0 qsl-rounded qsl-border qsl-border-gray-300 qsl-bg-white qsl-px-3 qsl-text-sm qsl-text-gray-700 focus:qsl-border-gray-500 focus:qsl-outline-none"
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
              所请求的实例：{{ callsignId }}
            </option>
            <option
              v-for="instance in instances.data.value.items"
              :key="instance.callsignId"
              :value="instance.callsignId"
            >
              {{ instance.callsign }} · {{ instance.callsignId }} ·
              {{ displayTimeText(displayInstant(instance.createdAt, timeZone)) }}
            </option>
          </select>
        </label>
        <VEmpty
          v-else
          title="尚无可访问的呼号实例"
          :message="
            instances.data.value.canCreate
              ? '创建我方呼号后即可开始录入通联。'
              : '请联系呼号管理员。'
          "
        >
          <template v-if="instances.data.value.canCreate" #actions>
            <VButton :route="{ name: 'QslTeam' }">前往团队管理创建我方呼号</VButton>
          </template>
        </VEmpty>
      </template>
      <template v-if="callsignId">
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
            title="此实例已封锁，当前仅可查看"
            description="普通账号后台访问与原收件确认链接已暂停，超管仅可查看及办理治理操作，普通业务写入暂停。可在团队管理中解封；库存和寄送事实保持不变。"
          />
          <nav :aria-label="`${moduleTitle}导航`" class="qsl-text-xs qsl-text-gray-500">
            <RouterLink
              :to="{ name: overviewRoute, query: { callsignId } }"
              class="hover:qsl-text-gray-900 hover:qsl-underline"
              >{{ moduleTitle }}</RouterLink
            >
            <template v-if="route.params.qsoId">
              <span> / </span>
              <RouterLink
                :to="{ name: 'QslQsoRecords', query: { callsignId, page: route.query.page } }"
                class="hover:qsl-text-gray-900 hover:qsl-underline"
                >通联记录</RouterLink
              >
            </template>
            <template v-if="route.name === 'QslQsoImports' || route.name === 'QslQsoImportDetail'">
              <span> / </span>
              <RouterLink
                :to="{ name: 'QslQsoRecords', query: { callsignId } }"
                class="hover:qsl-text-gray-900 hover:qsl-underline"
                >通联记录</RouterLink
              >
            </template>
            <template v-if="route.params.activityId">
              <span> / </span>
              <RouterLink
                :to="{ name: 'QslActivities', query: { callsignId } }"
                class="hover:qsl-text-gray-900 hover:qsl-underline"
                >活动管理</RouterLink
              >
            </template>
            <template
              v-if="route.params.cardId || route.params.designId || route.params.receivedId"
            >
              <span> / </span>
              <RouterLink
                :to="{
                  name: route.params.receivedId
                    ? 'QslReceivedItems'
                    : route.params.cardId
                      ? 'QslCardRecords'
                      : 'QslStock',
                  query: { callsignId },
                }"
                class="hover:qsl-text-gray-900 hover:qsl-underline"
                >{{
                  route.params.receivedId
                    ? '已收卡片'
                    : route.params.cardId
                      ? '卡片记录'
                      : '库存管理'
                }}</RouterLink
              >
            </template>
            <span v-if="route.meta.title !== moduleTitle"> / {{ route.meta.title }}</span>
            <span
              v-if="
                !(
                  current.data.value.permissions.p01Operate ||
                  current.data.value.permissions.p02Operate ||
                  current.data.value.permissions.p03Operate
                )
              "
            >
              · 只读</span
            >
          </nav>
          <RouterView v-slot="{ Component }">
            <component
              :is="Component"
              :key="`${callsignId}:${String(route.params.receivedId || route.params.qsoId || route.params.cardId || route.params.designId || route.params.activityId || '')}`"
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
