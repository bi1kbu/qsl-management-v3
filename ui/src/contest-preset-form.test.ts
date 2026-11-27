import { describe, expect, it } from 'vitest'
import type { ContestPresetField } from './activity-api'
import {
  contestFieldChoices,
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
