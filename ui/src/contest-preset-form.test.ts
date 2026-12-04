import { describe, expect, it } from 'vitest'
import type { ContestPresetField } from './activity-api'
import { movePresetField, presetFieldRows } from './activity-field-layout'
import {
  contestFieldChoices,
  hasSystemFieldLayout,
  missingSystemFields,
  parseContestPreset,
  replaceEditableContestFields,
} from './contest-preset-form'

describe('竞赛预设字段选择', () => {
  it('配对标准字段名称和变量名，并按 ADIF 类型给出初始控件', () => {
    const choices = contestFieldChoices({
      SRX: 'Integer',
      SRX_STRING: 'String',
      CQZ: 'PositiveInteger',
      TX_PWR: 'Number',
      QSO_RANDOM: 'Boolean',
      PROP_MODE: 'Enumeration',
      QSO_DATE_OFF: 'Date',
      FREQ: 'Number',
      CALL: 'String',
    })
    expect(choices.map(({ adifKey, type }) => [adifKey, type])).toEqual([
      ['CQZ', 'INTEGER'],
      ['PROP_MODE', 'CHOICE'],
      ['QSO_DATE_OFF', 'TEXT'],
      ['QSO_RANDOM', 'BOOLEAN'],
      ['SRX', 'INTEGER'],
      ['SRX_STRING', 'TEXT'],
      ['TX_PWR', 'NUMBER'],
    ])
    expect(choices.find(({ adifKey }) => adifKey === 'SRX')).toMatchObject({
      name: '收到的序号',
      label: '收到的序号 · SRX',
    })
  })

  it('替换可配置字段时保留旧基础字段的值，忽略传入的基础字段修改', () => {
    const current: ContestPresetField = {
      name: '现有默认模式',
      adifKey: 'MODE',
      defaultValue: 'SSB',
      type: 'TEXT',
      required: false,
    }
    const editable: ContestPresetField = {
      name: '交换编号',
      adifKey: 'EXCHANGE_ID',
      type: 'INTEGER',
      required: true,
    }
    const imported = parseContestPreset(
      JSON.stringify({
        version: 1,
        fields: [{ ...current, adifKey: 'mode', defaultValue: 'CW' }, editable],
      }),
    )
    expect(replaceEditableContestFields({ version: 1, fields: [current] }, imported)).toEqual({
      version: 1,
      fields: [current, editable],
    })
  })
})

describe('活动字段布局', () => {
  function field(
    adifKey: string,
    row?: number,
    width?: ContestPresetField['width'],
  ): ContestPresetField {
    return { name: adifKey, adifKey, type: 'TEXT', required: false, row, width }
  }

  it('按行权重拼接同行字段，未指定行的字段保留自动布局顺序', () => {
    const fields = [
      field('QTH', 9, '1/3'),
      field('COMMENT'),
      field('MY_CITY', -1, '1/2'),
      field('GRIDSQUARE', 9, '1/3'),
      field('RST_SENT'),
      field('RIG', 9, '1/3'),
    ]
    const order = () =>
      presetFieldRows(fields).map(({ row, fields }) => [row, fields.map(({ adifKey }) => adifKey)])
    expect(order()).toEqual([
      [-1, ['MY_CITY']],
      [9, ['QTH', 'GRIDSQUARE', 'RIG']],
      [null, ['COMMENT', 'RST_SENT']],
    ])
    movePresetField(fields, 'RIG', 'QTH')
    movePresetField(fields, 'GRIDSQUARE', 'MY_CITY')
    expect(order()).toEqual([
      [-1, ['MY_CITY']],
      [9, ['RIG', 'QTH', 'GRIDSQUARE']],
      [null, ['COMMENT', 'RST_SENT']],
    ])
  })

  it('JSON 保存行权重和比例，旧预设缺省有效', () => {
    const fields = [field('QTH', 0, '1/4'), field('COMMENT')]
    const json = JSON.stringify({ version: 1, fields })
    expect(parseContestPreset(json).fields).toEqual(fields)
    expect(() => parseContestPreset(json.replace('"row":0', '"row":0.5'))).toThrow()
    expect(() => parseContestPreset(json.replace('"1/4"', '"1/5"'))).toThrow()
  })

  it('预设 JSON 载入隐藏字段时采用自动布局，并要求设置默认值', () => {
    const hidden = { ...field('COMMENT', 4, '1/2'), hidden: true, defaultValue: '值守' }
    const imported = parseContestPreset(JSON.stringify({ version: 1, fields: [hidden] }))
    expect(replaceEditableContestFields({ version: 1, fields: [] }, imported).fields).toEqual([
      { ...hidden, row: null, width: null },
    ])
    expect(() =>
      parseContestPreset(JSON.stringify({ version: 1, fields: [{ ...hidden, defaultValue: '' }] })),
    ).toThrow()
    expect(() =>
      parseContestPreset(JSON.stringify({ version: 1, fields: [{ ...hidden, adifKey: 'CALL' }] })),
    ).toThrow()
  })

  it('固定字段和附加字段共同行内排序并随 JSON 导入，固定定义不能覆盖', () => {
    const coreFields = missingSystemFields([])
    const optional = field('QTH', 10, '1/4')
    const fixed = {
      ...coreFields.find(({ adifKey }) => adifKey === 'CALL')!,
      row: 10,
      width: '1/4' as const,
    }
    const fields = [fixed, optional]
    movePresetField(fields, 'QTH', 'CALL')
    const imported = parseContestPreset(JSON.stringify({ version: 1, fields }))
    const current = field('CALL')
    current.defaultValue = 'BI1ABC'
    const saved = replaceEditableContestFields({ version: 1, fields: [current] }, imported)
    expect(saved.fields).toEqual([optional, { ...current, row: 10, width: '1/4' }])
    expect(hasSystemFieldLayout(saved.fields)).toBe(true)
    expect(hasSystemFieldLayout([current])).toBe(false)
  })
})
