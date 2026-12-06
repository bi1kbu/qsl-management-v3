import { beforeEach, expect, it, vi } from 'vitest'
import { axiosInstance } from '@halo-dev/api-client'
import { commandMustKeepOriginal, receivedCardApi } from './received-card-api'
import { emptyEyeballFields } from './eyeball-form'

vi.mock('@halo-dev/api-client', () => ({ axiosInstance: { get: vi.fn(), post: vi.fn() } }))
const get = vi.mocked(axiosInstance.get)
const post = vi.mocked(axiosInstance.post)
beforeEach(() => {
  get.mockReset()
  post.mockReset()
})
it('回卡提交保留完整原命令，QSL不伪造日志且眼球不带交换登记ID', async () => {
  const card = { cardId: 'new-card' }
  post.mockResolvedValue({ data: card })
  const qsl = {
    card: {
      requestId: 'qsl-request',
      cardDesignId: 'design-1',
      qsoIds: ['real-qso'],
      qsoVersions: { 'real-qso': 3 },
      designVersion: 2,
    },
    receivedVersion: 5,
    reason: null,
  }
  await expect(receivedCardApi.replyQsl('station/a', 'received/1', qsl)).resolves.toBe(card)
  expect(post).toHaveBeenLastCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/station%2Fa/received-items/received%2F1/reply-qsl',
    qsl,
  )
  const eye = {
    requestId: 'eye-request',
    cardDesignId: 'design-1',
    designVersion: 2,
    receivedVersion: 5,
    kind: 'OFFLINE' as const,
    fields: {
      ...emptyEyeballFields('BI1KBU/P'),
      call: 'JA1ABC/P',
      exchangeDate: '2026-10-28',
      exchangeTime: '10:11',
    },
    occasion: '交流活动',
    reason: '人工核对',
  }
  await expect(receivedCardApi.replyEyeball('station/a', 'received/1', eye)).resolves.toBe(card)
  expect(post).toHaveBeenLastCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/station%2Fa/received-items/received%2F1/reply-eyeball',
    eye,
  )
  expect(eye).not.toHaveProperty('exchangeId')
})
it('普通校验和版本冲突允许核对修改，未知结果后持续保留原请求', () => {
  for (const status of [400, 401, 403, 404, 409])
    expect(commandMustKeepOriginal(false, status)).toBe(false)
  for (const status of [undefined, 500, 503])
    expect(commandMustKeepOriginal(false, status)).toBe(true)
  for (const status of [400, 401, 403, 409, 500, undefined])
    expect(commandMustKeepOriginal(true, status)).toBe(true)
})
it('候选查询按原实例和准确来物编号，将呼号及其他筛选交给服务端', async () => {
  const value = { items: [], page: 2, size: 20, total: 0 }
  get.mockResolvedValue({ data: value })
  await expect(
    receivedCardApi.candidates('station/a', 'received/1', 2, {
      type: 'EYEBALL_OFFLINE',
      keyword: ' ja1 ',
      call: ' JA1ABC/P ',
      cardId: 'card-1',
    }),
  ).resolves.toBe(value)
  expect(get).toHaveBeenCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/station%2Fa/received-items/received%2F1/card-candidates',
    {
      params: {
        page: 2,
        size: 20,
        type: 'EYEBALL_OFFLINE',
        keyword: ' ja1 ',
        call: ' JA1ABC/P ',
        cardId: 'card-1',
      },
    },
  )
})
it('人工关联与解除分别传递原请求、卡版本、来物版本和中文原因', async () => {
  const value = { cardId: 'card/1', current: true }
  post.mockResolvedValue({ data: value })
  const input = {
    requestId: 'original-link',
    cardId: 'card/1',
    cardVersion: 8,
    receivedVersion: 3,
    reason: '原文保留\n人工核对',
  }
  await expect(receivedCardApi.link('station/a', 'received/1', input)).resolves.toBe(value)
  expect(post).toHaveBeenCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/station%2Fa/received-items/received%2F1/card-links',
    input,
  )
  const unlink = { requestId: 'original-unlink', cardVersion: 9, reason: '错误更正' }
  await receivedCardApi.unlink('station/a', 'received/1', 'card/1', unlink)
  expect(post).toHaveBeenLastCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/station%2Fa/received-items/received%2F1/card-links/card%2F1/unlink',
    unlink,
  )
})
it('历史匹配与迁移续办保留当前版本和原请求身份', async () => {
  const scope = '/apis/console.api.qsl.halo.run/v1alpha1/instances/station%2Fa'
  const receive = scope + '/received-items/received%2F1'
  get.mockResolvedValue({ data: { status: 'CANDIDATES', receivedVersion: 5, candidates: [] } })
  await expect(receivedCardApi.matching('station/a', 'received/1')).resolves.toMatchObject({
    status: 'CANDIDATES',
    receivedVersion: 5,
  })
  expect(get).toHaveBeenLastCalledWith(receive + '/matching')
  post.mockResolvedValue({ data: {} })
  await receivedCardApi.rematch('station/a', 'received/1', 5)
  expect(post).toHaveBeenLastCalledWith(receive + '/matching', { receivedVersion: 5 })
  const move = {
    requestId: 'move',
    sourceCardVersion: 3,
    targetCardId: 'card/2',
    targetCardVersion: 12,
    receivedVersion: 5,
    reason: '人工核对选错',
  }
  await receivedCardApi.move('station/a', 'received/1', 'card/1', move)
  expect(post).toHaveBeenLastCalledWith(receive + '/card-links/card%2F1/move', move)
  await receivedCardApi.resumeMove('station/a', 'received/1', move.requestId)
  expect(post).toHaveBeenLastCalledWith(receive + '/card-links/resume-move', { requestId: 'move' })
  await receivedCardApi.resumeCardMatching('station/a', 'card/2')
  expect(post).toHaveBeenLastCalledWith(scope + '/cards/card%2F2/received-matching')
})
