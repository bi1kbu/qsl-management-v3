import { describe, expect, it } from 'vitest'
import { parseQsoCapacity } from './card-capacity'

describe('parseQsoCapacity', () => {
  it.each([
    ['1', 1],
    [' 02 ', 2],
    ['24', 24],
  ])('accepts positive integer %s', (value, expected) => {
    expect(parseQsoCapacity(value)).toBe(expected)
  })

  it.each(['', '0', '-1', '1.5', '2.0', '9007199254740992'])(
    'rejects invalid capacity %s',
    (value) => {
      expect(parseQsoCapacity(value)).toBeNull()
    },
  )
})
