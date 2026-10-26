const resources: Record<string, string> = {
  Qso: '通联',
  QsoExport: '通联导出',
  ImportBatch: '导入批次',
  Card: '卡片',
  CardBuildTask: '批量建卡任务',
  CardDesign: '卡款',
  CardDesignOrder: '卡款顺序',
  CardBatch: '印刷批次',
  CallsignInstance: '呼号实例',
  CallsignGrant: '共享授权',
  Activity: '活动',
  Parcel: '包裹',
  Bureau: '卡片局',
}

export function auditResourceText(value: string) {
  return resources[value] ? `${resources[value]}（${value}）` : value
}

// Keep null and the empty string distinct, without inventing a historical value.
export function auditValueText(value: string | null) {
  return value === null ? '无值（null）' : value === '' ? '空字符串' : value
}
