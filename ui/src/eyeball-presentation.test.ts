import { expect, it } from 'vitest'
import { ownGivingConflict, givingFactText } from './eyeball-presentation'
it('仅我方声明未给且具体卡已面交时提示核对，不把无卡的历史给过事实判为冲突', () => {
  expect(ownGivingConflict('NOT_GIVEN', 1)).toBe(true)
  expect(ownGivingConflict('NOT_GIVEN', 0)).toBe(false)
  expect(ownGivingConflict('GIVEN', 0)).toBe(false)
  expect(ownGivingConflict('GIVEN', 2)).toBe(false)
  expect(ownGivingConflict('UNKNOWN', 2)).toBe(false)
  expect(givingFactText('UNKNOWN')).toBe('未知')
})
