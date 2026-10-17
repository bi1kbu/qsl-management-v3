import { onBeforeUnmount, onMounted, onScopeDispose, type Ref } from 'vue'
import {
  onBeforeRouteLeave,
  onBeforeRouteUpdate,
  useRouter,
  type RouteLocationNormalized,
} from 'vue-router'
import { Dialog } from '@halo-dev/components'

export function useUnsavedForm(dirty: Ref<boolean>, saving: Ref<boolean>) {
  const router = useRouter()
  let approved: { from: string; path: string } | undefined
  const clearApproval = () => {
    approved = undefined
  }
  const stopAfter = router.afterEach(clearApproval)
  const stopError = router.onError(clearApproval)
  onScopeDispose(() => {
    stopAfter()
    stopError()
  })

  const canLeave = (to: RouteLocationNormalized, from: RouteLocationNormalized) => {
    if (saving.value) return false
    if (!dirty.value) return true
    // 原生菜单补入实例 query 会重启导航，同一次已确认的离开不再重复弹窗。
    if (approved?.from === from.fullPath && approved.path === to.path) return true
    return new Promise<boolean>((resolve) => {
      Dialog.warning({
        title: '放弃尚未保存的修改？',
        description: '离开后将放弃这些修改，已保存的通联不会受影响。',
        confirmText: '放弃并离开',
        cancelText: '继续填写',
        showCancel: true,
        onConfirm: () => {
          approved = { from: from.fullPath, path: to.path }
          resolve(true)
        },
        onCancel: () => resolve(false),
      })
    })
  }
  onBeforeRouteLeave(canLeave)
  onBeforeRouteUpdate(canLeave)

  const beforeUnload = (event: BeforeUnloadEvent) => {
    if (dirty.value || saving.value) {
      event.preventDefault()
      event.returnValue = ''
    }
  }
  onMounted(() => window.addEventListener('beforeunload', beforeUnload))
  onBeforeUnmount(() => window.removeEventListener('beforeunload', beforeUnload))
}
