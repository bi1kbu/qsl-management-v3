import { computed, nextTick, onScopeDispose, shallowRef, watch, type Ref } from 'vue'
import {
  onBeforeRouteLeave,
  onBeforeRouteUpdate,
  useRouter,
  type RouteLocationNormalized,
} from 'vue-router'

interface ScopedDestination {
  to: RouteLocationNormalized
  callsignId: string
  fullPath: string
}

export function useInstanceRouteScope(
  validatedCallsignId: Ref<string | undefined>,
  fallbackId?: () => string | undefined,
) {
  const router = useRouter()
  const candidate = shallowRef<ScopedDestination>()
  const active = shallowRef<ScopedDestination>()
  const failure = shallowRef<string>()
  const latestNavigation = shallowRef<RouteLocationNormalized>()
  let historyNavigation: { to: string; from: string } | undefined
  let restoredHistory: RouteLocationNormalized | undefined
  let applying: ScopedDestination | undefined
  let disposed = false

  // 捕获候选不改变当前表单；无参目标真正提交后才暂停业务视图和请求。
  const normalizing = computed(
    () =>
      candidate.value?.to === router.currentRoute.value ||
      (active.value?.to === router.currentRoute.value && !failure.value),
  )
  const stopHistory = router.options.history.listen((to, from) => {
    historyNavigation = { to, from }
  })
  const destination = (to: RouteLocationNormalized, callsignId: string): ScopedDestination => ({
    to,
    callsignId,
    fullPath: router.resolve({
      path: to.path,
      hash: to.hash,
      query: { ...to.query, callsignId },
    }).fullPath,
  })
  const preserveScope = (to: RouteLocationNormalized, from: RouteLocationNormalized) => {
    latestNavigation.value = to
    const job = active.value
    if (job?.to === from && job.fullPath === to.fullPath) return

    const sourceId =
      typeof from.query.callsignId === 'string'
        ? from.query.callsignId
        : job?.to === from
          ? job.callsignId
          : undefined
    const restoringHistory =
      historyNavigation?.to === to.fullPath && historyNavigation.from === from.fullPath
    candidate.value =
      !restoringHistory &&
      to.meta.qslInstance &&
      to.meta.qslInstance === from.meta.qslInstance &&
      to.query.callsignId === undefined &&
      sourceId &&
      (job?.to === from || sourceId === validatedCallsignId.value)
        ? destination(to, sourceId)
        : undefined
    if (candidate.value?.fullPath === from.fullPath) {
      candidate.value = undefined
      return false
    }
  }
  onBeforeRouteUpdate(preserveScope)
  onBeforeRouteLeave(preserveScope)

  async function applyScope(job: ScopedDestination) {
    if (applying === job) return
    applying = job
    // 先完成原导航和已确认离开的表单卸载，让宿主收尾进度条；不在守卫内重定向。
    await nextTick()
    try {
      if (
        disposed ||
        active.value !== job ||
        router.currentRoute.value !== job.to ||
        latestNavigation.value
      ) {
        return
      }
      failure.value = undefined
      const rejected = await router.replace(job.fullPath)
      if (active.value === job && router.currentRoute.value === job.to && rejected) {
        failure.value = '未能进入当前呼号的目标页面，请重试。'
      }
    } catch (error) {
      if (!disposed && active.value === job && router.currentRoute.value === job.to) {
        failure.value =
          error instanceof Error ? `页面切换失败：${error.message}` : '页面切换失败，请重试。'
      }
    } finally {
      if (applying === job) applying = undefined
    }
  }

  const stopAfter = router.afterEach((to, from, navigationFailure) => {
    if (historyNavigation?.to === to.fullPath && historyNavigation.from === from.fullPath) {
      if (!navigationFailure) restoredHistory = to
      historyNavigation = undefined
    }
    if (latestNavigation.value === to) latestNavigation.value = undefined
    if (candidate.value?.to === to) {
      if (!navigationFailure) {
        active.value = candidate.value
        failure.value = undefined
      }
      candidate.value = undefined
    }
    const job = active.value
    if (!job) return
    if (router.currentRoute.value !== job.to) {
      active.value = undefined
      failure.value = undefined
    } else if (!latestNavigation.value && !failure.value && to.fullPath !== job.fullPath) {
      void applyScope(job)
    }
  })
  const stopError = router.onError((error, to) => {
    if (latestNavigation.value === to) latestNavigation.value = undefined
    if (candidate.value?.to === to) candidate.value = undefined
    if (historyNavigation?.to === to.fullPath) historyNavigation = undefined
    if (
      active.value?.to === router.currentRoute.value &&
      to.fullPath !== active.value.fullPath &&
      !latestNavigation.value
    ) {
      failure.value = `页面切换失败：${error.message}`
    }
  })

  watch(
    [router.currentRoute, () => fallbackId?.(), latestNavigation],
    ([to, id, navigating]) => {
      if (
        !id ||
        navigating ||
        !to.meta.qslInstance ||
        to.query.callsignId !== undefined ||
        to === restoredHistory ||
        candidate.value?.to === to ||
        active.value?.to === to
      ) {
        return
      }
      // New layouts (including a different permission scope) first load their own candidate list.
      const job = destination(to, id)
      failure.value = undefined
      active.value = job
      void applyScope(job)
    },
    { immediate: true, flush: 'post' },
  )

  async function retry() {
    const job = active.value
    if (job && router.currentRoute.value === job.to) await applyScope(job)
  }

  onScopeDispose(() => {
    disposed = true
    candidate.value = undefined
    active.value = undefined
    stopHistory()
    stopAfter()
    stopError()
  })
  return { normalizing, failure, retry }
}
