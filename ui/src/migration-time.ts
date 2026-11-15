export interface MigrationTimeContext {
  readonly browserTimeZone: string
}

/** Capture at migration preview/start; persist with the plan and reuse it on resume. */
export function captureMigrationTimeContext(): MigrationTimeContext {
  const browserTimeZone = Intl.DateTimeFormat().resolvedOptions().timeZone
  if (!browserTimeZone) throw new Error('无法读取浏览器时区，请检查浏览器设置后重新发起迁移。')
  return Object.freeze({ browserTimeZone })
}
