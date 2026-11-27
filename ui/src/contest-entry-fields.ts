import type { ContestPresetField } from './activity-api'

export function contestOptions(field: ContestPresetField | undefined, current: string) {
  let values: { label: string; value: string }[]
  if (field?.type === 'BOOLEAN') {
    values = [
      { value: 'Y', label: '是' },
      { value: 'N', label: '否' },
    ]
  } else if (field?.type === 'CHOICE') {
    values = (field.options ?? []).map((value) => ({ value, label: value }))
  } else {
    return undefined
  }
  return [
    { value: '', label: '请选择' },
    ...(current && !values.some(({ value }) => value === current)
      ? [{ value: current, label: `当前填写值：${current}` }]
      : []),
    ...values,
  ]
}

export function contestInputHint(field: ContestPresetField | undefined) {
  if (field?.type === 'INTEGER' || field?.type === 'NUMBER') {
    const description = field.type === 'INTEGER' ? '整数' : '十进制数'
    return [
      description,
      ...(field.min == null ? [] : [`最小 ${field.min}`]),
      ...(field.max == null ? [] : [`最大 ${field.max}`]),
    ].join(' · ')
  }
  return field?.maxLength == null ? undefined : `最多 ${field.maxLength} 字`
}
