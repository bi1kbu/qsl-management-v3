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
  EqslTemplate: '电子卡模板',
  EqslMailTemplate: '邮件文字模板',
  QrzSettings: 'QRZ邮箱查询设置',
  EqslCard: '电子卡',
  EqslSendTask: '电子卡发卡任务',
  EqslSendAttempt: '电子卡发送记录',
  CardDesignOrder: '卡款顺序',
  CallsignInstance: '呼号实例',
  ApplicationSiteSettings: '站点设置',
  CallsignGrant: '共享授权',
  Activity: '活动',
  Parcel: '包裹',
  Bureau: '卡片局',
  PrintConfiguration: '打印配置',
  PrintTemplateBinding: '卡款模板关联',
}

export function auditResourceText(value: string) {
  return resources[value] ? `${resources[value]}（${value}）` : value
}

export function auditFieldText(resource: string, field: string): string {
  if (resource === 'CallsignInstance' && field === 'gridMapEnabled')
    return '公开实例地图（gridMapEnabled）'
  if (resource === 'ApplicationSiteSettings' && field === 'gridMapShowCallsigns')
    return '全站地图显示对方呼号（gridMapShowCallsigns）'
  if (resource === 'ReceivedItem' && field === 'fields.source') return '收到来源（fields.source）'
  if (resource === 'PrintConfiguration' && field === 'kind') return '配置类型（kind）'
  if (resource === 'PrintConfiguration' && field === 'contentDigest')
    return '内容摘要（contentDigest）'
  if (resource === 'PrintTemplateBinding') {
    const fields: Record<string, string> = {
      cardDesignId: '卡款编号',
      cardType: '卡片类型',
      designLayoutKey: '卡款版式',
      templateId: '共享模板编号',
      templateRevision: '模板修订标识',
    }
    return fields[field] ? `${fields[field]}（${field}）` : field
  }
  const usage =
    resource === 'CardDesign'
      ? cardUsageOptions.find((option) => field === `usages.${option.key}`)
      : undefined
  return usage ? `${usage.label}可用（${field}）` : field
}

// Keep null and the empty string distinct, without inventing a historical value.
export function auditValueText(value: string | null) {
  return value === null ? '未记录' : value === '' ? '空白' : value
}

export function auditActionText(resource: string, action: string): string {
  if (resource === 'SharedProfile' && action === 'SOFT_DELETE_CLAIMED')
    return '删除已认领档案（SOFT_DELETE_CLAIMED）'
  if (resource === 'Qso' && action === 'ALLOW_CARD') return '恢复发卡资格（ALLOW_CARD）'
  if (resource === 'Card' && action === 'RECORD_HANDOVER')
    return '记录或核实面交（RECORD_HANDOVER）'
  if (resource === 'PrintTemplateBinding') {
    const actions: Record<string, string> = {
      CREATE: '关联模板',
      UPDATE: '更换模板',
      CONFIRM: '重新确认关联',
      DELETE: '解除关联',
    }
    return actions[action] ? `${actions[action]}（${action}）` : action
  }
  if (resource === 'PrintConfiguration') {
    const actions: Record<string, string> = {
      CREATE: '上传打印配置',
      UPDATE: '更新打印配置',
      DELETE: '删除打印配置',
      READ: '读取打印配置',
    }
    return actions[action] ? `${actions[action]}（${action}）` : action
  }
  if (resource === 'ReceivedItem') {
    const actions: Record<string, string> = {
      CREATE: '登记收到实物',
      UPDATE: '更正收到实物',
      SOFT_DELETE: '删除实物',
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
