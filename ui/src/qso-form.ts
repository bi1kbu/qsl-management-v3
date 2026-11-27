import type { Qso, QsoInput } from './api'
import type { ActivityMode } from './activity-api'

export function emptyQso(stationCallsign: string): QsoInput {
  return {
    stationCallsign,
    call: '',
    callSubject: '',
    qsoDate: '',
    timeOn: '',
    mode: '',
    band: '',
    freq: '',
    myCity: '',
    myGridsquare: '',
    qth: '',
    address: '',
    gridsquare: '',
    myRig: '',
    myAntenna: '',
    myFeedline: '',
    txPwr: '',
    rig: '',
    antenna: '',
    feedline: '',
    rxPwr: '',
    details: {},
    confirmFrequencyConflict: false,
  }
}

export function qsoToForm(qso: Pick<Qso, keyof QsoInput>): QsoInput {
  return {
    stationCallsign: qso.stationCallsign ?? '',
    call: qso.call ?? '',
    callSubject: qso.callSubject ?? '',
    qsoDate: qso.qsoDate ?? '',
    timeOn: qso.timeOn ?? '',
    mode: qso.mode ?? '',
    band: qso.band ?? '',
    freq: qso.freq ?? '',
    myCity: qso.myCity ?? '',
    myGridsquare: qso.myGridsquare ?? '',
    qth: qso.qth ?? '',
    address: qso.address ?? '',
    gridsquare: qso.gridsquare ?? '',
    myRig: qso.myRig ?? '',
    myAntenna: qso.myAntenna ?? '',
    myFeedline: qso.myFeedline ?? '',
    txPwr: qso.txPwr ?? '',
    rig: qso.rig ?? '',
    antenna: qso.antenna ?? '',
    feedline: qso.feedline ?? '',
    rxPwr: qso.rxPwr ?? '',
    details: { ...qso.details },
    confirmFrequencyConflict: false,
  }
}

/** 用于必填反馈与编辑确认；最终合法性和确认要求由服务端校验。 */
export function qsoMissingFields(input: QsoInput, entryMode?: ActivityMode): string[] {
  const missing: string[] = []
  if (!input.stationCallsign.trim()) missing.push('请填写本次我方完整呼号。')
  if (!input.call.trim()) missing.push('请填写对方完整呼号。')
  if (!input.qsoDate.trim()) missing.push('请填写通联日期（UTC）。')
  if (!input.timeOn.trim()) missing.push('开始时间请填写 HH:mm 或 HH:mm:ss（UTC），保留已知精度。')
  if (!input.mode.trim()) missing.push('请填写通联模式。')
  if (!input.band.trim() && !input.freq.trim()) missing.push('波段与频率至少填写一项。')
  if (entryMode === 'CONTEST') return missing
  if (!input.myCity.trim() && !input.myGridsquare.trim() && !input.details?.myCityIntl?.trim()) {
    missing.push('我方位置至少填写通联地点（城市）或网格中的一项。')
  }
  if (
    !input.qth.trim() &&
    !input.gridsquare.trim() &&
    !input.details?.qthIntl?.trim() &&
    (entryMode === 'REGULAR' || (!input.address.trim() && !input.details?.addressIntl?.trim()))
  ) {
    missing.push(
      entryMode === 'REGULAR'
        ? '对方位置至少填写通联地点或网格中的一项。'
        : '对方位置至少填写通联地点、邮寄地址或网格中的一项。',
    )
  }
  return missing
}

export function qsoFormErrors(
  input: QsoInput,
  allowIncomplete = false,
  entryMode?: ActivityMode,
): string[] {
  const errors = allowIncomplete ? [] : qsoMissingFields(input, entryMode)
  if (input.qsoDate && !/^\d{4}-\d{2}-\d{2}$/.test(input.qsoDate))
    errors.push('请填写通联日期（UTC）。')
  if (input.timeOn && !/^([01]\d|2[0-3]):[0-5]\d(?::[0-5]\d)?$/.test(input.timeOn)) {
    errors.push('开始时间请填写 HH:mm 或 HH:mm:ss（UTC），保留已知精度。')
  }
  if (input.freq && (!/^\d+(\.\d+)?$/.test(input.freq) || Number(input.freq) <= 0)) {
    errors.push('频率应为大于 0 的十进制数，单位 MHz。')
  }
  for (const [label, value] of [
    ['我方发射功率', input.txPwr],
    ['对方发射功率', input.rxPwr],
  ]) {
    if (value && !/^\d+(\.\d+)?$/.test(value)) {
      errors.push(`${label}应为大于或等于 0 的十进制数，单位 W；未知请留空。`)
    }
  }
  return errors
}
