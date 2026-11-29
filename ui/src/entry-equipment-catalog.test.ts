import { effectScope } from 'vue'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { api } from './api'
import {
  equipmentCandidates,
  equipmentChoices,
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
    {
      category: 'ANTENNA',
      brand: null,
      model: 'Inverted V Dipole',
      chineseName: '倒 V 偶极天线',
      aliases: ['倒 V'],
    },
  ],
}

afterEach(() => vi.resetAllMocks())

describe('录入日志的设备型号联想', () => {
  it('本地按中文品牌及型号别名过滤，并保存英文标准名称', () => {
    const index = indexEquipmentCatalog(catalog)
    expect(equipmentCandidates(index, 'RIG', '艾可 便携705', [])).toEqual([
      {
        id: 'Icom IC-705',
        value: 'Icom IC-705',
        label: 'Icom IC-705（艾可慕 IC-705）',
        source: 'MODEL',
      },
    ])
    expect(equipmentCandidates(index, 'RIG', 'icom ic-705', [])).toHaveLength(1)
    expect(equipmentCandidates(index, 'RIG', '艾可', [])).toHaveLength(1)
    expect(equipmentCandidates(index, 'ANTENNA', 'IC-705', [])).toEqual([])
  })

  it('用中文别名找到无品牌天线，保存值仅包含类型名称', () => {
    const index = indexEquipmentCatalog(catalog)
    expect(equipmentCandidates(index, 'ANTENNA', '倒 V', [])).toEqual([
      {
        id: 'Inverted V Dipole',
        value: 'Inverted V Dipole',
        label: 'Inverted V Dipole（倒 V 偶极天线）',
        source: 'MODEL',
      },
    ])
    expect(equipmentCandidates(index, 'ANTENNA', '艾可 倒V', [])).toEqual([])
  })

  it('同名曾用项优先，只列一次', () => {
    const index = indexEquipmentCatalog(catalog)
    const used = {
      id: 'previous',
      value: 'Icom IC-705',
      label: 'Icom IC-705',
      source: 'USED' as const,
    }
    expect(equipmentCandidates(index, 'RIG', '艾可 705', [used])).toEqual([used])
  })

  it('活动候选和型号候选共同显示，等价名称只列一次', () => {
    const index = indexEquipmentCatalog(catalog)
    const candidates = equipmentCandidates(index, 'RIG', '705', [])
    expect(equipmentChoices(['Icom IC-705', '手填电台'], '705', candidates)).toEqual([
      { id: 'activity:Icom IC-705', value: 'Icom IC-705', source: 'ACTIVITY' },
    ])
    expect(equipmentChoices(['手填电台'], '', [])).toHaveLength(1)
    expect(equipmentChoices(['手填电台'], '新手填名称', [])).toEqual([])
    const activity = Array.from({ length: 50 }, (_, index) => `活动电台 ${index + 1}`)
    expect(equipmentChoices(activity, '', candidates).map(({ value }) => value)).toEqual([
      ...activity,
      'Icom IC-705',
    ])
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
