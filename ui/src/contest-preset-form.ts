import type { ContestFieldType, ContestPreset, ContestPresetField } from './activity-api'
import { isPresetFieldWidth } from './activity-field-layout'
import { isContestCoreField } from './activity-form-defaults'

export const contestFieldTypes: { label: string; value: ContestFieldType }[] = [
  { label: '文本', value: 'TEXT' },
  { label: '整数', value: 'INTEGER' },
  { label: '十进制数', value: 'NUMBER' },
  { label: '选择', value: 'CHOICE' },
  { label: '是否', value: 'BOOLEAN' },
]

export const emptyContestPreset = (): ContestPreset => ({ version: 1, fields: [] })
export const contestFieldLimit = 48

export const requiredPresetRows = [
  { key: 'CALL', name: '对方完整呼号', type: '文本' },
  { key: 'QSO_DATE', name: '通联日期（UTC）', type: '日期' },
  { key: 'TIME_ON', name: '开始时间（UTC）', type: '时间' },
  { key: 'FREQ', name: '发射频率（MHz）', type: '十进制数' },
  { key: 'MODE', name: '通联模式', type: '选择' },
] as const
export type SystemPresetKey = (typeof requiredPresetRows)[number]['key']

export function isSystemPresetKey(key: string): key is SystemPresetKey {
  return requiredPresetRows.some((row) => row.key === key)
}

function systemField(key: SystemPresetKey): ContestPresetField {
  const name = requiredPresetRows.find((row) => row.key === key)?.name ?? key
  return { name, adifKey: key, type: 'SYSTEM', required: true, options: [] }
}

export function missingSystemFields(fields: readonly ContestPresetField[]) {
  const keys = new Set(fields.map(({ adifKey }) => adifKey))
  return requiredPresetRows.filter(({ key }) => !keys.has(key)).map(({ key }) => systemField(key))
}

export function hasSystemFieldLayout(fields: readonly ContestPresetField[]) {
  return (
    fields.some(
      (field) =>
        isSystemPresetKey(field.adifKey) &&
        (field.type === 'SYSTEM' || field.row != null || field.width != null),
    ) || requiredPresetRows.every(({ key }) => fields.some(({ adifKey }) => adifKey === key))
  )
}

export function configuredFieldCount(fields: readonly ContestPresetField[]) {
  return fields.filter(({ type }) => type !== 'SYSTEM').length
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
  const existingCore = new Map(
    current.fields
      .filter(({ adifKey }) => isContestCoreField(adifKey))
      .map((field) => [field.adifKey, field]),
  )
  const importedFields = replacement.fields.flatMap((field) => {
    if (!isContestCoreField(field.adifKey)) return [field]
    const key = field.adifKey
    if (
      !isSystemPresetKey(key) ||
      (field.type !== 'SYSTEM' && field.row == null && field.width == null)
    ) {
      return []
    }
    const previous = existingCore.get(key) ?? systemField(key)
    existingCore.delete(key)
    return [{ ...previous, row: field.row ?? null, width: field.width ?? null }]
  })
  return copyContestPreset({
    version: current.version,
    fields: [...existingCore.values(), ...importedFields],
  })
}

export function copyContestPreset(value: ContestPreset): ContestPreset {
  return {
    version: value.version,
    fields: value.fields.map((field) => ({
      ...field,
      ...(field.hidden ? { row: null, width: null } : {}),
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
  'row',
  'width',
  'hidden',
])

function supportedField(value: unknown): value is ContestPresetField {
  return (
    object(value) &&
    Object.keys(value).every((key) => fieldKeys.has(key)) &&
    typeof value.name === 'string' &&
    typeof value.adifKey === 'string' &&
    (value.type === 'SYSTEM' || contestFieldTypes.some(({ value: type }) => type === value.type)) &&
    typeof value.required === 'boolean' &&
    (value.hidden === undefined || typeof value.hidden === 'boolean') &&
    [value.defaultValue, value.min, value.max].every(
      (item) => item == null || typeof item === 'string',
    ) &&
    (value.maxLength == null ||
      (typeof value.maxLength === 'number' && Number.isInteger(value.maxLength))) &&
    (value.row == null || (typeof value.row === 'number' && Number.isSafeInteger(value.row))) &&
    (value.width == null || isPresetFieldWidth(value.width)) &&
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
    value.fields.length > contestFieldLimit + requiredPresetRows.length ||
    !value.fields.every(supportedField) ||
    configuredFieldCount(value.fields) > contestFieldLimit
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
  if (fields.some(({ adifKey, type }) => type === 'SYSTEM' && !isSystemPresetKey(adifKey))) {
    throw new Error('系统固定字段的 ADIF 变量名无效。')
  }
  const invalidHidden = fields.find(
    ({ adifKey, defaultValue, hidden }) =>
      hidden && (isContestCoreField(adifKey) || !defaultValue?.trim()),
  )
  if (invalidHidden) throw new Error(`仅设置了默认值的附加字段可以隐藏：${invalidHidden.name}`)
  return { version: value.version, fields }
}
