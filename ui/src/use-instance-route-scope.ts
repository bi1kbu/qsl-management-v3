import { onScopeDispose, type Ref } from 'vue'
import {
  onBeforeRouteLeave,
  onBeforeRouteUpdate,
  useRouter,
  type RouteLocationNormalized,
} from 'vue-router'

export function useInstanceRouteScope(hasValidatedInstance: Ref<boolean>) {
  const router = useRouter()
  let restoringHistory = false
  const stopHistory = router.options.history.listen(() => {
    restoringHistory = true
  })
  const stopAfter = router.afterEach(() => {
    restoringHistory = false
  })
  const stopError = router.onError(() => {
    restoringHistory = false
  })

  // 只为主动导航保留已验证的实例；前进/后退严格恢复历史 URL。
  const preserveScope = (to: RouteLocationNormalized, from: RouteLocationNormalized) => {
    if (
      !restoringHistory &&
      to.meta.qslInstance === true &&
      !to.query.callsignId &&
      typeof from.query.callsignId === 'string' &&
      hasValidatedInstance.value
    ) {
      return {
        path: to.path,
        hash: to.hash,
        query: { ...to.query, callsignId: from.query.callsignId },
      }
    }
  }
  onBeforeRouteUpdate(preserveScope)
  onBeforeRouteLeave(preserveScope)

  onScopeDispose(() => {
    stopHistory()
    stopAfter()
    stopError()
  })
}
