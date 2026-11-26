import { expect, it } from 'vitest'
import type { MigrationJob } from './migration-api'
import {
  estimateMigrationWrite,
  migrationPhase,
  sampleMigrationWrite,
  type MigrationWriteSamples,
} from './migration-progress'

function job(changes: Partial<MigrationJob> = {}): MigrationJob {
  return {
    id: 'migration-one',
    version: 5,
    state: 'RUNNING',
    stage: 'WRITE',
    actor: 'admin',
    createdAt: '2026-10-01T00:00:00Z',
    reason: null,
    completed: 0,
    total: 1000,
    callsignId: null,
    ...changes,
  }
}

function progress(points: [number, number][]) {
  let samples: MigrationWriteSamples | undefined
  for (const [at, completed] of points)
    samples = sampleMigrationWrite(samples, job({ completed }), at)
  return samples
}

it('只根据本次观察的写入增量估时，至少观察15秒而不使用任务创建时间', () => {
  let samples = progress([
    [0, 200],
    [12_000, 320],
  ])
  expect(estimateMigrationWrite(samples, 12_000)).toEqual({ state: 'estimating' })
  samples = sampleMigrationWrite(samples, job({ completed: 350 }), 15_000)
  expect(estimateMigrationWrite(samples, 15_000)).toEqual({
    state: 'estimated',
    remainingMs: 65_000,
  })
})

it('最近一分钟的速度替代更早速度，样本数量受时间窗口限制', () => {
  let samples = progress([
    [0, 0],
    [15_000, 150],
  ])
  for (let second = 30; second <= 90; second += 15)
    samples = sampleMigrationWrite(samples, job({ completed: 150 + second - 15 }), second * 1000)
  expect(samples?.points[0]).toEqual({ at: 30_000, completed: 165 })
  expect(estimateMigrationWrite(samples, 90_000)).toEqual({
    state: 'estimated',
    remainingMs: 775_000,
  })
})

it('停滞不显示旧估时，重新出现进展后重新采样', () => {
  let samples = progress([
    [0, 0],
    [15_000, 150],
    [30_000, 150],
  ])
  expect(estimateMigrationWrite(samples, 30_000)).toEqual({ state: 'stalled' })
  samples = sampleMigrationWrite(samples, job({ completed: 160 }), 33_000)
  expect(estimateMigrationWrite(samples, 33_000)).toEqual({ state: 'estimating' })
})

it('没有写入进展时说明尚无法估计，读取过期也不沿用旧速度', () => {
  expect(
    estimateMigrationWrite(
      progress([
        [0, 0],
        [15_000, 0],
      ]),
      15_000,
    ),
  ).toEqual({
    state: 'stalled',
  })
  const samples = progress([
    [0, 0],
    [15_000, 150],
  ])
  expect(estimateMigrationWrite(samples, 30_001)).toEqual({ state: 'estimating' })
  const fresh = sampleMigrationWrite(samples, job({ completed: 400 }), 31_000)
  expect(estimateMigrationWrite(fresh, 31_000)).toEqual({ state: 'estimating' })
})

it.each<Partial<MigrationJob>>([
  { id: 'migration-two', completed: 160 },
  { version: 6, completed: 160 },
  { total: 2000, completed: 160 },
  { completed: 10 },
])('任务、执行版本、总数改变或计数回退时重新建立基线：%j', (changes) => {
  const samples = progress([
    [0, 0],
    [15_000, 150],
  ])
  const fresh = sampleMigrationWrite(samples, job(changes), 18_000)
  expect(estimateMigrationWrite(fresh, 18_000)).toEqual({ state: 'estimating' })
  expect(fresh?.points).toHaveLength(1)
})

it.each<Partial<MigrationJob>>([
  { state: 'PAUSED' },
  { state: 'FAILED' },
  { stage: 'PREPARE' },
  { stage: 'VERIFY' },
  { stage: 'AUDIT' },
  { completed: 1000 },
  { total: 0 },
  { completed: -1 },
])('离开有效写入状态时清除采样：%j', (changes) => {
  expect(
    sampleMigrationWrite(
      progress([
        [0, 0],
        [15_000, 150],
      ]),
      job(changes),
      18_000,
    ),
  ).toBeUndefined()
})

it('计数写满时仍是核验，只有完成状态才表示迁移完成', () => {
  expect(migrationPhase(job({ completed: 1000 }))).toBe('写入完成，正在核验')
  expect(migrationPhase(job({ stage: 'VERIFY', completed: 1000 }))).toBe('核验附件与原数据')
  expect(migrationPhase(job({ stage: 'AUDIT', completed: 1000 }))).toBe('记录迁移结果')
  expect(migrationPhase(job({ state: 'COMPLETED', stage: 'COMPLETE', completed: 1000 }))).toBe(
    '迁移完成',
  )
})
