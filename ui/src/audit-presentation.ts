import { cardUsageOptions } from './card-design-usages'

const resources: Record<string, string> = {
  Qso: '通联',
  EyeballExchange: '眼球登记',
  QsoExport: '通联导出',
  ImportBatch: '导入批次',
  Card: '卡片',
  ReceivedItem: '收到实物',
  CardBuildTask: '批量建卡任务',
  CardDesign: '卡款',
  CardDesignOrder: '卡款顺序',
  CallsignInstance: '呼号实例',
  CallsignGrant: '共享授权',
  Activity: '活动',
  Parcel: '包裹',
  Bureau: '卡片局',
}

export function auditResourceText(value: string) {
  return resources[value] ? `${resources[value]}（${value}）` : value
}

export function auditFieldText(resource: string, field: string): string {
  if (resource === 'ReceivedItem' && field === 'fields.source') return '收到来源（fields.source）'
  const usage =
    resource === 'CardDesign'
      ? cardUsageOptions.find((option) => field === `usages.${option.key}`)
      : undefined
  return usage ? `${usage.label}可用（${field}）` : field
}

// Keep null and the empty string distinct, without inventing a historical value.
export function auditValueText(value: string | null) {
  return value === null ? '无值（null）' : value === '' ? '空字符串' : value
}

export function auditActionText(resource: string, action: string): string {
  if (resource === 'Qso' && action === 'ALLOW_CARD') return '恢复发卡资格（ALLOW_CARD）'
  if (resource === 'Card' && action === 'RECORD_HANDOVER')
    return '记录或核实面交（RECORD_HANDOVER）'
  if (resource === 'ReceivedItem') {
    const actions: Record<string, string> = {
      CREATE: '登记收到实物',
      UPDATE: '更正收到实物',
      SOFT_DELETE: '软删除实物',
      READ_CONTENT: '读取实物资料',
    }
    return actions[action] ? `${actions[action]}（${action}）` : action
  }
  if (resource !== 'EyeballExchange') return action
  const actions: Record<string, string> = {
    CREATE: '新增登记',
    UPDATE: '更正登记',
    READ_CONTENT: '读取登记内容',
  }
  const label = actions[action]
  return label ? `${label}（${action}）` : action
}
