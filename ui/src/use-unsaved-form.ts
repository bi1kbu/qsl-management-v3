import { onBeforeUnmount, onMounted, type Ref } from 'vue'
import { onBeforeRouteLeave, onBeforeRouteUpdate } from 'vue-router'
import { Dialog } from '@halo-dev/components'

export function useUnsavedForm(dirty: Ref<boolean>, saving: Ref<boolean>) {
  const canLeave = () => {
    if (saving.value) return false
    if (!dirty.value) return true
    return new Promise<boolean>((resolve) => {
      Dialog.warning({
        title: '放弃尚未保存的修改？',
        description: '离开后将放弃这些修改，已保存的数据不会受影响。',
        confirmText: '放弃并离开',
        cancelText: '继续填写',
        showCancel: true,
        onConfirm: () => {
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
