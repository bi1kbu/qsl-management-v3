import { effectScope, ref } from 'vue'
import { describe, expect, it } from 'vitest'
import { useListExpansion } from './use-list-expansion'

describe('列表展开的页面范围', () => {
  it('跨列表只打开当前记录，旧列表刷新或卸载不会收起新列表', () => {
    const firstScope = effectScope()
    const secondScope = effectScope()
    const firstItems = ref(['a'])
    const secondItems = ref(['b'])
    const first = firstScope.run(() => useListExpansion(firstItems))!
    const second = secondScope.run(() => useListExpansion(secondItems))!

    first.toggle('a')
    second.toggle('b')
    expect(first.expandedId.value).toBeUndefined()
    expect(second.expandedId.value).toBe('b')
    firstItems.value = ['a', 'c']
    firstScope.stop()
    expect(second.expandedId.value).toBe('b')

    secondItems.value = ['d']
    expect(second.expandedId.value).toBeUndefined()
    secondScope.stop()
  })

  it('两个列表使用相同记录编号仍可切换，重复点击当前项收起', () => {
    const scope = effectScope()
    const [first, second] = scope.run(() => [
      useListExpansion(() => 'first'),
      useListExpansion(() => 'second'),
    ])!
    first.toggle('1')
    second.toggle('1')
    expect(first.expandedId.value).toBeUndefined()
    expect(second.expandedId.value).toBe('1')
    second.toggle('1')
    expect(second.expandedId.value).toBeUndefined()
    scope.stop()
  })
})
