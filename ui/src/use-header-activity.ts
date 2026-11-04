import {
  inject,
  onScopeDispose,
  provide,
  shallowRef,
  watch,
  type InjectionKey,
  type Ref,
  type ShallowRef,
} from 'vue'

export type HeaderActivity = {
  label: string
  disabled: boolean
  onSelect: () => void
}

const headerActivityKey: InjectionKey<ShallowRef<HeaderActivity | undefined>> =
  Symbol('qsl-header-activity')

export function provideHeaderActivity() {
  const activity = shallowRef<HeaderActivity>()
  provide(headerActivityKey, activity)
  return activity
}

export function useHeaderActivity(source: Readonly<Ref<HeaderActivity | undefined>>) {
  const activity = inject(headerActivityKey)
  if (!activity) throw new Error('活动页头必须位于呼号实例布局内。')
  let published: HeaderActivity | undefined
  watch(
    source,
    (value) => {
      published = value
      activity.value = value
    },
    { immediate: true, flush: 'sync' },
  )
  onScopeDispose(() => {
    if (activity.value === published) activity.value = undefined
  })
}
