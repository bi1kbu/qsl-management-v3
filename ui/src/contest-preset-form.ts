import type { ContestFieldType, ContestPreset, ContestPresetField } from './activity-api'
import { isContestCoreField, type ContestCoreKey } from './activity-form-defaults'

export const contestFieldTypes: { label: string; value: ContestFieldType }[] = [
  { label: '文本', value: 'TEXT' },
  { label: '整数', value: 'INTEGER' },
  { label: '十进制数', value: 'NUMBER' },
  { label: '选择', value: 'CHOICE' },
  { label: '是否', value: 'BOOLEAN' },
]

export const emptyContestPreset = (): ContestPreset => ({ version: 1, fields: [] })
export const contestFieldLimit = 48

export const contestCoreRows: Record<ContestCoreKey, { name: string; type: string }> = {
  QSO_DATE: { name: '通联日期（UTC）', type: '日期' },
  TIME_ON: { name: '开始时间（UTC）', type: '时间' },
  STATION_CALLSIGN: { name: '我方完整呼号', type: '文本' },
  CALL: { name: '对方完整呼号', type: '文本' },
  MODE: { name: '通联模式', type: '选择' },
  FREQ: { name: '发射频率（MHz）', type: '十进制数' },
  BAND: { name: '发射波段', type: '选择' },
}

const fieldNames: Record<string, string> = {
  ADDRESS: '对方通信地址',
  AGE: '对方年龄',
  ANTENNA: '对方天线',
  ARRL_SECT: '对方 ARRL 分区',
  BAND_RX: '接收波段',
  CHECK: '首次持照年份',
  CLASS: '竞赛组别',
  COMMENT: '通联备注',
  CONTEST_ID: '竞赛标识',
  CONT: '对方大洲',
  COUNTRY: '对方国家或地区',
  CQZ: '对方 CQ 分区',
  DXCC: '对方 DXCC 实体',
  FREQ_RX: '接收频率（MHz）',
  GRIDSQUARE: '对方网格',
  IOTA: '对方 IOTA 岛屿编号',
  ITUZ: '对方 ITU 分区',
  MY_ANTENNA: '我方天线',
  MY_ARRL_SECT: '我方 ARRL 分区',
  MY_CITY: '我方通联地点',
  MY_CQ_ZONE: '我方 CQ 分区',
  MY_GRIDSQUARE: '我方网格',
  MY_ITU_ZONE: '我方 ITU 分区',
  MY_RIG: '我方设备',
  NAME: '对方姓名',
  NOTES: '详细备注',
  OPERATOR: '操作员呼号',
  PFX: '对方呼号前缀',
  PRECEDENCE: '竞赛优先级代号',
  PROP_MODE: '传播方式',
  QSO_DATE_OFF: '结束日期（UTC）',
  QSO_RANDOM: '随机通联',
  QTH: '对方通联地点',
  RIG: '对方设备',
  RST_RCVD: '收到的信号报告',
  RST_SENT: '发出的信号报告',
  RX_PWR: '对方功率（W）',
  SAT_MODE: '卫星模式',
  SAT_NAME: '卫星名称',
  SRX: '收到的序号',
  SRX_STRING: '收到的交换内容',
  STX: '发出的序号',
  STX_STRING: '发出的交换内容',
  SUBMODE: '通联子模式',
  TIME_OFF: '结束时间（UTC）',
  TX_PWR: '我方发射功率（W）',
}

export function contestFieldChoices(catalog: Record<string, string>) {
  return Object.entries(catalog)
    .filter(([key]) => !isContestCoreField(key))
    .sort(([left], [right]) => left.localeCompare(right))
    .map(([adifKey, adifType]) => {
      const type: ContestFieldType =
        adifType === 'Boolean'
          ? 'BOOLEAN'
          : adifType === 'Number'
            ? 'NUMBER'
            : adifType === 'Integer' || adifType === 'PositiveInteger'
              ? 'INTEGER'
              : adifType === 'Enumeration'
                ? 'CHOICE'
                : 'TEXT'
      const intlName = adifKey.endsWith('_INTL') && fieldNames[adifKey.slice(0, -5)]
      const name =
        fieldNames[adifKey] || (intlName ? `${intlName}（国际字符）` : adifKey.replace(/_/g, ' '))
      return { name, adifKey, type, label: `${name} · ${adifKey}` }
    })
}

export function replaceEditableContestFields(current: ContestPreset, replacement: ContestPreset) {
  return copyContestPreset({
    version: current.version,
    fields: [
      ...current.fields.filter((field) => isContestCoreField(field.adifKey)),
      ...replacement.fields.filter((field) => !isContestCoreField(field.adifKey)),
    ],
  })
}

export function copyContestPreset(value: ContestPreset): ContestPreset {
  return {
    version: value.version,
    fields: value.fields.map((field) => ({
      ...field,
      options: field.options?.map((choice) => choice.trim()).filter(Boolean) ?? field.options,
    })),
  }
}

function object(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

const fieldKeys = new Set([
  'name',
  'adifKey',
  'type',
  'required',
  'defaultValue',
  'maxLength',
  'min',
  'max',
  'options',
])

function supportedField(value: unknown): value is ContestPresetField {
  return (
    object(value) &&
    Object.keys(value).every((key) => fieldKeys.has(key)) &&
    typeof value.name === 'string' &&
    typeof value.adifKey === 'string' &&
    contestFieldTypes.some(({ value: type }) => type === value.type) &&
    typeof value.required === 'boolean' &&
    [value.defaultValue, value.min, value.max].every(
      (item) => item == null || typeof item === 'string',
    ) &&
    (value.maxLength == null ||
      (typeof value.maxLength === 'number' && Number.isInteger(value.maxLength))) &&
    (value.options == null ||
      (Array.isArray(value.options) && value.options.every((item) => typeof item === 'string')))
  )
}

/** Check the imported structure before rendering. The server validates all field rules on save. */
export function parseContestPreset(text: string): ContestPreset {
  if (text.length > 256 * 1024) throw new Error('预设 JSON 过大。')
  const value: unknown = JSON.parse(text)
  if (
    !object(value) ||
    Object.keys(value).some((key) => key !== 'version' && key !== 'fields') ||
    value.version !== 1 ||
    !Array.isArray(value.fields) ||
    value.fields.length > contestFieldLimit ||
    !value.fields.every(supportedField)
  ) {
    throw new Error('请使用版本 1 的预设 JSON，核对字段名称和参数类型。')
  }
  const fields = value.fields.map((field) => ({
    ...field,
    adifKey: field.adifKey.trim().toUpperCase(),
  }))
  if (new Set(fields.map(({ adifKey }) => adifKey)).size !== fields.length) {
    throw new Error('ADIF 变量名不能重复。')
  }
  return { version: value.version, fields }
}
