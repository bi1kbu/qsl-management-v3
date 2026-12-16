import { api, type Qso, type QsoInput } from './api'
import { bandsForFrequency, type QsoBandOption } from './qso-field-options'
import { qsoMissingFields, qsoToForm } from './qso-form'
import { qsoQueryApi } from './qso-query-api'
import { writeFailure } from './request-failure'

export type QsoOverwriteField = 'mode' | 'freq' | 'qth' | 'notes'
export type QsoBatchCommand =
  | { action: 'activity'; activityId: string }
  | { action: 'delete' }
  | {
      action: 'overwrite'
      field: QsoOverwriteField
      value: string
      confirmIncomplete: boolean
      bands?: QsoBandOption[]
    }

export interface QsoBatchResult {
  qsoId: string
  call: string
  outcome: 'saved' | 'failed' | 'unconfirmed'
  message: string
}

export function qsoOverwriteInput(
  qso: Qso,
  field: QsoOverwriteField,
  value: string,
  bands: QsoBandOption[] = [],
): QsoInput {
  const input = qsoToForm(qso)
  if (field === 'notes') input.details = { ...input.details, notes: value }
  else input[field] = value
  // 保留手填波段。仅空波段使用服务端提供的目录唯一推导，不确认或掩盖冲突。
  if (field === 'freq' && !input.band.trim()) {
    const matches = bandsForFrequency(value, bands)
    if (matches.length === 1) input.band = matches[0]
  }
  return input
}

/** 前台逐条提交；停止只影响后续记录，已经提交的记录仍须等待结果。 */
export async function runQsoBatch(
  callsignId: string,
  records: readonly Qso[],
  command: QsoBatchCommand,
  stopped: () => boolean,
  accept: (result: QsoBatchResult) => void,
): Promise<void> {
  for (const qso of records) {
    if (stopped()) break
    const row = { qsoId: qso.qsoId, call: qso.call || qso.qsoId }
    if (command.action === 'overwrite' && !command.value.trim()) {
      accept({ ...row, outcome: 'failed', message: '覆盖内容不能为空；批量操作不清空字段。' })
      break
    }
    try {
      let updated: Qso
      let message: string
      if (command.action === 'delete') {
        updated = await qsoQueryApi.softDelete(callsignId, qso)
        message = '已删除；卡片关联和库存耗用保留'
      } else if (command.action === 'activity') {
        updated = await qsoQueryApi.changeActivity(callsignId, qso, command.activityId)
        message = qso.activityId === command.activityId ? '已绑定该活动' : '已修改活动'
      } else {
        const input = qsoOverwriteInput(qso, command.field, command.value, command.bands)
        const missing = qsoMissingFields(input)
        if (missing.length && !command.confirmIncomplete) {
          accept({ ...row, outcome: 'failed', message: `尚未确认保留缺项：${missing.join(' ')}` })
          continue
        }
        updated = await api.updateQso(callsignId, qso.qsoId, {
          ...input,
          version: qso.version,
          confirmIncomplete: missing.length > 0 && command.confirmIncomplete,
        })
        message = updated.version === qso.version ? '未变化（原内容已是所填值）' : '已保存覆盖内容'
      }
      accept({
        ...row,
        outcome: 'saved',
        message: updated.auditPending
          ? `${message}；审计待补记`
          : updated.referencePending
            ? `${message}；共享资料待补充`
            : message,
      })
      if (updated.auditPending || updated.referencePending) break
    } catch (cause) {
      const failure = writeFailure(cause)
      const unknown = failure.status === undefined || failure.status >= 500
      accept({ ...row, outcome: unknown ? 'unconfirmed' : 'failed', message: failure.message })
      // 明确拒绝单条写入时继续；权限失效或写入结果未知时停止，不自动重发。
      if (![400, 404, 409].includes(failure.status ?? 0)) break
    }
  }
}
