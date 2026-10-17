import { expect, it } from 'vitest'
import { createSubmission } from './submission'

it('同内容失败重试保持标识；内容更改及成功后的下一笔使用新标识', () => {
  const submission = createSubmission()
  const original = submission.forBody({ callsign: 'BI1KBU' })
  expect(submission.forBody({ callsign: 'BI1KBU' })).toBe(original)
  const edited = submission.forBody({ callsign: 'BI1KBU/P' })
  expect(edited).not.toBe(original)
  submission.reset()
  expect(submission.forBody({ callsign: 'BI1KBU/P' })).not.toBe(edited)
})
