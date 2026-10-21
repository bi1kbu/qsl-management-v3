// 核实时间始终按UTC录入；只校验日期，不通过Date重新序列化丢失小数精度。
export function verifiedAtUtc(value: string): string | null {
  if (!value.trim()) return null
  const parts = /^(\d{4}-\d{2}-\d{2})T([01]\d|2[0-3]):([0-5]\d)(?::([0-5]\d)(\.\d{1,9})?)?Z?$/.exec(
    value,
  )
  if (!parts)
    throw new Error('核实时间须为UTC日期时间，例如2026-10-20T12:30，可填写秒及最多9位小数。')
  const date = new Date(`${parts[1]}T00:00:00Z`)
  if (!Number.isFinite(date.getTime()) || date.toISOString().slice(0, 10) !== parts[1]) {
    throw new Error('核实时间的日期无效，请核对实际日期。')
  }
  return `${parts[1]}T${parts[2]}:${parts[3]}:${parts[4] || '00'}${parts[5] || ''}Z`
}
