import { expect, it } from 'vitest'
import { receivedImageDrafts, receivedImageInputs } from './received-images'
import type { ReceivedImageView } from './received-api'
it('只提交当前图片标识与面向/用途，不复制历史或客户端文件名路径作为可信快照', () => {
  const saved: ReceivedImageView = {
    reference: {
      attachmentName: 'image-1',
      side: 'FRONT',
      purpose: '正面',
      fileName: 'Halo 名称.jpg',
      path: '/saved.jpg',
    },
    url: '/saved.jpg',
    unavailableReason: null,
  }
  const draft = receivedImageDrafts([saved])
  draft[0].input.side = 'BACK'
  draft[0].input.purpose = ''
  expect(saved.reference.side).toBe('FRONT')
  expect(receivedImageInputs(draft)).toEqual([
    { attachmentName: 'image-1', side: 'BACK', purpose: null },
  ])
  expect(receivedImageInputs([])).toEqual([])
})
