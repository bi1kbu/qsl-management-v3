export type TimeDisplayMode = 'utc' | 'local'

export interface DisplayTime {
  date: string
  time: string
  offset: string
}

export interface DisplayQsoEndTime {
  value: DisplayTime
  dateInferred: boolean
}

const datePattern = /^\d{4}-\d{2}-\d{2}$/
const timePattern = /^(?:[01]\d|2[0-3]):[0-5]\d(?::[0-5]\d)?$/

function formatTime(instant: Date, seconds: boolean, timeZone: string): DisplayTime {
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone,
    calendar: 'gregory',
    numberingSystem: 'latn',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    ...(seconds ? { second: '2-digit' as const } : {}),
    hourCycle: 'h23',
    timeZoneName: 'longOffset',
  }).formatToParts(instant)
  const values = Object.fromEntries(parts.map(({ type, value }) => [type, value]))
  return {
    date: `${values.year.padStart(4, '0')}-${values.month}-${values.day}`,
    time: `${values.hour}:${values.minute}${seconds ? `:${values.second}` : ''}`,
    // ICU versions spell zero offset as either GMT or GMT+00:00.
    offset: values.timeZoneName.replace(/^GMT(?:[+-]00:00)?$/, 'UTC').replace('GMT', 'UTC'),
  }
}

// UTC source values may have minute precision; conversion must not invent known seconds.
export function displayQsoTime(
  date: string | null | undefined,
  time: string | null | undefined,
  timeZone: string,
): DisplayTime | undefined {
  if (!date || !time || !datePattern.test(date) || !timePattern.test(time)) return undefined
  const seconds = time.length === 8
  const instant = new Date(`${date}T${time}${seconds ? '' : ':00'}Z`)
  if (!Number.isFinite(instant.getTime()) || instant.toISOString().slice(0, 10) !== date) {
    return undefined
  }
  return formatTime(instant, seconds, timeZone)
}

/** Converts a saved end time without writing an inferred date back to the QSO. */
export function displayQsoEndTime(
  startDate: string | null | undefined,
  startTime: string | null | undefined,
  endDate: string | undefined,
  endTime: string | undefined,
  timeZone: string,
): DisplayQsoEndTime | undefined {
  if (!endTime || !timePattern.test(endTime)) return undefined
  let date = endDate
  let dateInferred = false
  if (!date) {
    if (!startDate || !startTime || !displayQsoTime(startDate, startTime, 'UTC')) return undefined
    if (!displayQsoTime(startDate, endTime, 'UTC')) return undefined
    const precision = startTime.length === 8 && endTime.length === 8 ? 8 : 5
    const startClock = startTime.slice(0, precision)
    const endClock = endTime.slice(0, precision)
    const inferredDate = endClock < startClock ? nextUtcDate(startDate) : startDate
    if (!inferredDate) return undefined
    date = inferredDate
    dateInferred = true
  }
  const value = displayQsoTime(date, endTime, timeZone)
  return value ? { value, dateInferred } : undefined
}

function nextUtcDate(date: string): string | undefined {
  const [year, month, day] = date.split('-').map(Number)
  const nextDate = new Date(Date.UTC(year, month - 1, day + 1)).toISOString().slice(0, 10)
  return datePattern.test(nextDate) ? nextDate : undefined
}

export function displayInstant(value: string, timeZone: string): DisplayTime | undefined {
  // The API's Instant is explicitly UTC; a browser-local interpretation is never a fallback.
  if (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?Z$/.test(value)) return undefined
  return displayQsoTime(value.slice(0, 10), value.slice(11, 19), timeZone)
}

export function displayTimeText(value: DisplayTime | undefined): string {
  return value ? `${value.date} ${value.time} ${value.offset}` : '时间资料不完整或无效，无法换算'
}
