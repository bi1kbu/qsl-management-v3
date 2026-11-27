import { effectScope } from 'vue'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { api } from './api'
import {
  equipmentCandidates,
  indexEquipmentCatalog,
  useEntryEquipmentSuggestions,
} from './entry-equipment-catalog'
import { referenceApi, type EquipmentEntryOptions } from './reference-api'

vi.mock('./api', () => ({ api: { referenceSuggestions: vi.fn() } }))
vi.mock('./reference-api', () => ({ referenceApi: { equipmentEntryOptions: vi.fn() } }))

const catalog: EquipmentEntryOptions = {
  brands: [{ name: 'Icom', chineseName: '艾可慕' }],
  models: [
    {
      category: 'RIG',
      brand: 'Icom',
      model: 'IC-705',
      chineseName: null,
      aliases: ['便携 705'],
    },
    { category: 'ANTENNA', brand: 'Icom', model: 'AH-705', chineseName: null, aliases: [] },
  ],
}

afterEach(() => vi.resetAllMocks())

describe('录入日志的设备型号联想', () => {
  it('本地按中文品牌及型号别名过滤，并保存英文标准名称', () => {
    const index = indexEquipmentCatalog(catalog)
    expect(equipmentCandidates(index, 'RIG', '便携705', '艾可', [])).toEqual([
      {
        id: 'Icom IC-705',
        value: 'Icom IC-705',
        label: 'Icom IC-705（艾可慕 IC-705）',
        source: 'MODEL',
      },
    ])
    expect(equipmentCandidates(index, 'ANTENNA', 'IC-705', '', [])).toEqual([])
    expect(equipmentCandidates(index, 'FEEDLINE', '', '艾可', [])).toEqual([])
  })

  it('同名曾用项优先，只列一次', () => {
    const index = indexEquipmentCatalog(catalog)
    const used = {
      id: 'previous',
      value: 'Icom IC-705',
      label: 'Icom IC-705',
      source: 'USED' as const,
    }
    expect(equipmentCandidates(index, 'RIG', '705', '艾可', [used])).toEqual([used])
  })

  it('整页预载一次目录，同一通联对象和类别共用曾用查询', async () => {
    vi.mocked(referenceApi.equipmentEntryOptions).mockResolvedValue(catalog)
    vi.mocked(api.referenceSuggestions).mockResolvedValue({
      subject: 'BI1ABC',
      requiresSubject: false,
      items: [
        { id: 'used', value: 'Icom IC-705', source: 'USED' },
        { id: 'other', value: 'Other', source: 'MODEL' },
      ],
    })
    const scope = effectScope()
    try {
      const page = scope.run(() => useEntryEquipmentSuggestions(() => true))
      if (!page) throw new Error('测试作用域未启用')
      await vi.waitFor(() => expect(page.catalog.value?.get('RIG')?.size).toBe(1))
      const first = page.usedModels('RIG', 'BI1ABC', '')
      const second = page.usedModels('RIG', 'bi1abc', '')
      expect(second).toBe(first)
      expect(await first).toEqual([{ id: 'used', value: 'Icom IC-705', source: 'USED' }])
      expect(api.referenceSuggestions).toHaveBeenCalledTimes(1)
      await page.usedModels('RIG', 'BI1ABD', '')
      expect(api.referenceSuggestions).toHaveBeenCalledTimes(2)
      expect(referenceApi.equipmentEntryOptions).toHaveBeenCalledTimes(1)
    } finally {
      scope.stop()
    }
  })
})
