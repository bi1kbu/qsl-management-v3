import { expect, it } from 'vitest'
import { emptyEyeballFields } from './eyeball-form'
import { parcelAddressCandidates } from './parcel-form'

it('地址候选去除空值和首尾空白后去重，并保留来源QSO', () => {
  expect(
    parcelAddressCandidates({
      qsoSnapshots: [
        { qsoId: 'q1', address: '  1 Main St  ' },
        { qsoId: 'q2', address: '1 Main St' },
        { qsoId: 'q3', address: '2 Side St' },
        { qsoId: 'q4', address: ' ' },
      ],
    }),
  ).toEqual([
    { address: '1 Main St', qsoIds: ['q1', 'q2'] },
    { address: '2 Side St', qsoIds: ['q3'] },
  ])
})

it('眼球卡不使用通联地址作为寄送候选', () => {
  expect(
    parcelAddressCandidates({
      qsoSnapshots: [{ qsoId: 'q1', address: '1 Main St' }],
      eyeball: {
        exchangeId: null,
        kind: 'OFFLINE',
        occasion: '台聚',
        fields: emptyEyeballFields('BI1KBU'),
      },
    }),
  ).toEqual([])
})
