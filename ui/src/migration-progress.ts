import type { MigrationJob, MigrationStage } from './migration-api'

const sampleWindowMs = 60_000
const minimumSampleMs = 15_000
const maximumReadGapMs = 15_000

interface WritePoint {
  at: number
  completed: number
}

export interface MigrationWriteSamples {
  jobId: string
  version: number
  total: number
  lastAdvanceAt: number
  points: WritePoint[]
}

export type MigrationWriteEstimate =
  | { state: 'estimating' | 'stalled'; remainingMs?: never }
  | { state: 'estimated'; remainingMs: number }

export function sampleMigrationWrite(
  previous: MigrationWriteSamples | undefined,
  job: MigrationJob,
  now: number,
): MigrationWriteSamples | undefined {
  if (
    job.state !== 'RUNNING' ||
    job.stage !== 'WRITE' ||
    !Number.isInteger(job.completed) ||
    !Number.isInteger(job.total) ||
    job.completed < 0 ||
    job.completed >= job.total
  )
    return undefined

  const point = { at: now, completed: job.completed }
  const fresh = (): MigrationWriteSamples => ({
    jobId: job.id,
    version: job.version,
    total: job.total,
    lastAdvanceAt: now,
    points: [point],
  })
  const last = previous?.points.at(-1)
  if (
    !previous ||
    !last ||
    previous.jobId !== job.id ||
    previous.version !== job.version ||
    previous.total !== job.total ||
    now < last.at ||
    now - last.at > maximumReadGapMs ||
    job.completed < last.completed
  )
    return fresh()

  // After a stall, measure the new writing period rather than carrying an obsolete rate forward.
  if (job.completed > last.completed && last.at - previous.lastAdvanceAt >= minimumSampleMs)
    return fresh()
  if (now === last.at) return previous
  return {
    ...previous,
    lastAdvanceAt: job.completed > last.completed ? now : previous.lastAdvanceAt,
    points: [...previous.points.filter((sample) => now - sample.at <= sampleWindowMs), point],
  }
}

export function estimateMigrationWrite(
  samples: MigrationWriteSamples | undefined,
  now: number,
): MigrationWriteEstimate {
  const first = samples?.points[0]
  const last = samples?.points.at(-1)
  if (!samples || !first || !last || now < last.at || now - last.at > maximumReadGapMs)
    return { state: 'estimating' }
  if (now - samples.lastAdvanceAt >= minimumSampleMs) return { state: 'stalled' }
  const elapsed = last.at - first.at
  const written = last.completed - first.completed
  if (elapsed < minimumSampleMs || written <= 0) return { state: 'estimating' }
  return { state: 'estimated', remainingMs: ((samples.total - last.completed) * elapsed) / written }
}

const stages: Record<MigrationStage, string> = {
  SOURCE: '读取旧数据',
  ATTACHMENTS: '检查原附件',
  REVIEW: '等待核对迁移计划',
  PREFLIGHT: '检查迁移条件',
  PREPARE: '准备写入新业务',
  WRITE: '写入新业务',
  VERIFY: '核验附件与原数据',
  AUDIT: '记录迁移结果',
  COMPLETE: '完成最终核验',
}

export function migrationPhase(job: MigrationJob): string {
  if (job.state === 'COMPLETED') return '迁移完成'
  if (job.state === 'RUNNING' && job.stage === 'WRITE' && job.completed >= job.total)
    return '写入完成，正在核验'
  return stages[job.stage]
}
