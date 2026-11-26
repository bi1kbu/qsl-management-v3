import { expect, it } from 'vitest'
import {
  bandsForFrequency,
  compareDecimal,
  frequencyMatchesBand,
  nextDerivedBand,
  type QsoBandOption,
} from './qso-field-options'

const bands: QsoBandOption[] = [
  { name: '20m', from: '14', to: '14.35' },
  { name: '6m', from: '50', to: '54' },
  { name: '5m', from: '54.000001', to: '69.9' },
  { name: '2m', from: '144', to: '148' },
  { name: '70cm', from: '420', to: '450' },
  { name: 'overlap-a', from: '100', to: '101' },
  { name: 'overlap-b', from: '100.5', to: '102' },
]

it('精确比较十进制边界并忽略无关的尾随零', () => {
  expect(compareDecimal('14.3500', '14.35')).toBe(0)
  expect(compareDecimal('54.0000009', '54.000001')).toBe(-1)
  expect(compareDecimal('1e2', '100')).toBeUndefined()
  expect(bandsForFrequency('14.3500001', bands)).toEqual([])
  expect(bandsForFrequency('54.0000009', bands)).toEqual([])
})

it('从短波切换到 V 段或 U 段会更新自动值，手填和没有匹配的频率各自处理', () => {
  const fromHf = nextDerivedBand(bandsForFrequency('14.074', bands), '', undefined)
  expect(fromHf).toBe('20m')
  const fromVhf = nextDerivedBand(bandsForFrequency('145.500', bands), fromHf!, fromHf)
  expect(fromVhf).toBe('2m')
  expect(nextDerivedBand(bandsForFrequency('438.5', bands), fromVhf!, fromVhf)).toBe('70cm')
  expect(nextDerivedBand(bandsForFrequency('438.5', bands), '20m', undefined)).toBeUndefined()
  expect(nextDerivedBand(bandsForFrequency('150.5', bands), fromVhf!, fromVhf)).toBe('')
  expect(nextDerivedBand(bandsForFrequency('', bands), '20m', undefined)).toBeUndefined()
  expect(frequencyMatchesBand('438.5', ' 70CM ', bands)).toBe(true)
})

it('含首尾边界并保留多波段候选供用户选择', () => {
  expect(bandsForFrequency('14.000', bands)).toEqual(['20m'])
  expect(bandsForFrequency('14.35', bands)).toEqual(['20m'])
  expect(bandsForFrequency('54', bands)).toEqual(['6m'])
  expect(bandsForFrequency('54.000001', bands)).toEqual(['5m'])
  expect(bandsForFrequency('100.5', bands)).toEqual(['overlap-a', 'overlap-b'])
  expect(frequencyMatchesBand('100.5', 'overlap-b', bands)).toBe(true)
})
