import { describe, expect, it } from 'vitest'
import type { MigrationReceivedLink } from './migration-api'
import {
  chooseFirstMigrationCards,
  unresolvedMigrationLinks,
  selectedMigrationCards,
} from './migration-selection'

const row = (id: string, designs = ['earlier', 'later']): MigrationReceivedLink => ({
  sourceReceivedId: id,
  candidates: designs.map((sourceDesignId, index) => ({
    previewKey: `${id}-${index}`,
    sourceCardId: `old-${index}`,
    sourceDesignId,
    cardVersion: sourceDesignId,
  })),
  nonPhysicalReferences: [],
  initialChoice: null,
  pendingReason: 'CHOICE_REQUIRED',
  issues: [],
})

describe('迁移来物人工选择', () => {
  it('仅处理当前勾选未选项，保留手选、不关联和唯一原关系，不改变输入', () => {
    const unique = { ...row('unique', ['earlier']), initialChoice: { cardId: 'unique-0' } }
    const rows = [row('checked'), row('unchecked'), row('manual'), row('none'), unique]
    const choices = { manual: { cardId: 'manual-1' }, none: { cardId: null } }
    const result = chooseFirstMigrationCards(
      rows,
      choices,
      new Set(['checked', 'manual', 'none', 'unique']),
      { earlier: 2, later: 4 },
    )
    expect(result).toEqual({ ...choices, checked: { cardId: 'checked-0' } })
    expect(choices).toEqual({ manual: { cardId: 'manual-1' }, none: { cardId: null } })
    expect(unresolvedMigrationLinks(rows, result).map((item) => item.sourceReceivedId)).toEqual([
      'unchecked',
    ])
  })

  it('使用本次调整后的卡款顺序，不能按候选列表先后绑定', () => {
    expect(
      chooseFirstMigrationCards([row('one')], {}, new Set(['one']), { earlier: 8, later: 1 }),
    ).toEqual({ one: { cardId: 'one-1' } })
  })

  it.each([{ earlier: 1, later: 1 }, { earlier: 1, later: null }, { earlier: 1 }])(
    '最靠前卡款并列或排序缺项保持待选：%o',
    (order) => {
      expect(chooseFirstMigrationCards([row('one')], {}, new Set(['one']), order)).toEqual({})
    },
  )

  it('同一最靠前卡款有多张候选及预检问题均不能批量猜选', () => {
    const bad = {
      ...row('bad'),
      issues: [
        {
          kind: 'ReceiveRecord',
          sourceId: 'bad',
          sourcePosition: 1,
          path: '/spec',
          code: 'INVALID',
        },
      ],
    }
    expect(
      chooseFirstMigrationCards(
        [row('same', ['earlier', 'earlier']), bad],
        {},
        new Set(['same', 'bad']),
        { earlier: 1, later: 2 },
      ),
    ).toEqual({})
  })

  it('没有候选不需补造不关联决定，明确不关联与未选严格区分', () => {
    const rows = [row('empty', []), row('pending'), row('none')]
    expect(
      unresolvedMigrationLinks(rows, { none: { cardId: null } }).map(
        (item) => item.sourceReceivedId,
      ),
    ).toEqual(['pending'])
  })
})

it('Halo省略initialChoice空字段时仍计为待选并支持快捷绑定，显式不关联保持', () => {
  const rows: MigrationReceivedLink[] = JSON.parse(
    JSON.stringify(
      [
        row('pending'),
        row('manual'),
        row('none'),
        { ...row('fixed'), initialChoice: { cardId: 'fixed-0' } },
        { ...row('initial-none'), initialChoice: { cardId: null } },
      ],
      (key, value) => (key === 'initialChoice' && value === null ? undefined : value),
    ),
  )
  const choices = { manual: { cardId: 'manual-1' }, none: { cardId: null } }
  expect(rows[0]).not.toHaveProperty('initialChoice')
  expect(unresolvedMigrationLinks(rows, choices).map((item) => item.sourceReceivedId)).toEqual([
    'pending',
  ])
  const result = chooseFirstMigrationCards(
    rows,
    choices,
    new Set(rows.map((item) => item.sourceReceivedId)),
    { earlier: 1, later: 2 },
  )
  expect(result).toEqual({ ...choices, pending: { cardId: 'pending-0' } })
  expect(unresolvedMigrationLinks(rows, result)).toEqual([])
  expect(rows[0]).not.toHaveProperty('initialChoice')
})

it('keeps multiple reviewed edges and reads published single selections', () => {
  const choices = { one: { cardIds: ['one-0', 'one-1'] }, none: { cardIds: [] } }
  expect(
    chooseFirstMigrationCards([row('one'), row('none')], choices, new Set(['one', 'none']), {
      earlier: 1,
      later: 2,
    }),
  ).toEqual(choices)
  expect(unresolvedMigrationLinks([row('one'), row('none')], choices)).toEqual([])
  expect(selectedMigrationCards(choices.one)).toEqual(['one-0', 'one-1'])
  expect(selectedMigrationCards({ cardId: 'old-card' })).toEqual(['old-card'])
  expect(selectedMigrationCards({ cardId: null })).toEqual([])
})
