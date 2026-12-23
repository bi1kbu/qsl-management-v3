import { beforeEach, expect, it, vi } from 'vitest'
import { axiosInstance } from '@halo-dev/api-client'
import { cardApi } from './card-api'
import { designPhotos, photoInput } from './card-design-photos'
import { emptyQso } from './qso-form'
import { eyeballApi } from './eyeball-api'

vi.mock('@halo-dev/api-client', () => ({
  axiosInstance: { get: vi.fn(), put: vi.fn(), post: vi.fn() },
}))
const get = vi.mocked(axiosInstance.get)
const put = vi.mocked(axiosInstance.put)
const post = vi.mocked(axiosInstance.post)

beforeEach(() => {
  get.mockReset()
  put.mockReset()
  post.mockReset()
})

it('卡片逐条快照更正按实例、卡片和QSO ID调用专用端点', async () => {
  const card = { cardId: 'card-1', qsoSnapshots: [] }
  const input = {
    ...emptyQso('N0CALL'),
    call: 'W1ABC/P',
    version: 3,
    confirmIncomplete: true,
  }
  put.mockResolvedValue({ data: card })

  await expect(cardApi.updateCardQso('station/a', 'card/1', 'qso/1', input)).resolves.toBe(card)
  expect(put).toHaveBeenCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/station%2Fa/cards/card%2F1/qsos/qso%2F1',
    input,
  )
})

it('卡款列表保留每卡容量字段', async () => {
  const page = {
    items: [{ cardDesignId: 'design-1', qsoCapacity: 4 }],
    page: 1,
    size: 20,
    total: 1,
  }
  get.mockResolvedValue({ data: page })

  await expect(cardApi.designs('station', 1)).resolves.toBe(page)
  expect(page.items[0].qsoCapacity).toBe(4)
})

it.each(['QSL', 'EYEBALL_ONLINE', 'EYEBALL_OFFLINE'] as const)(
  '选择卡款传递实际场景 %s 由服务端筛选',
  async (usage) => {
    get.mockResolvedValue({ data: { items: [], page: 2, size: 20, total: 0 } })
    await cardApi.designs('station/a', 2, { selectable: true, usage })
    expect(get).toHaveBeenCalledWith(
      '/apis/console.api.qsl.halo.run/v1alpha1/instances/station%2Fa/carddesigns',
      { params: { page: 2, size: 20, selectable: true, usage } },
    )
  },
)

it('独立说明读取和清空使用专用端点，不混入卡片内容', async () => {
  const note = {
    cardId: 'card/1',
    version: 8,
    text: null,
    updatedBy: null,
    updatedAt: null,
    auditPending: false,
  }
  get.mockResolvedValue({ data: note })
  put.mockResolvedValue({ data: note })

  await expect(cardApi.note('station/a', 'card/1')).resolves.toBe(note)
  await expect(cardApi.updateNote('station/a', 'card/1', { version: 7, text: null })).resolves.toBe(
    note,
  )
  const path = '/apis/console.api.qsl.halo.run/v1alpha1/instances/station%2Fa/cards/card%2F1/note'
  expect(get).toHaveBeenCalledWith(path)
  expect(put).toHaveBeenCalledWith(path, { version: 7, text: null })
})

it.each([
  ['cards', '/cards'],
  ['deletedCards', '/cards/deleted'],
  ['pendingCards', '/audit-pending'],
] as const)('%s 查询传递全部筛选，未释放 false 不丢失', async (method, suffix) => {
  get.mockResolvedValue({ data: { items: [], total: 0, page: 2, size: 20 } })
  await cardApi[method]('station/a', 2, {
    cardDesignId: 'design-1',
    stage: 'MADE',
    released: false,
    delivery: 'OPERATION_PENDING',
  })
  expect(get).toHaveBeenCalledWith(
    `/apis/console.api.qsl.halo.run/v1alpha1/instances/station%2Fa${suffix}`,
    {
      params: {
        cardDesignId: 'design-1',
        stage: 'MADE',
        released: false,
        delivery: 'OPERATION_PENDING',
        page: 2,
        size: 20,
      },
    },
  )
})

it('库存摘要以重复 cardDesignId 参数批量读取，保留服务端零值与异常', async () => {
  const response = { items: [{ cardDesignId: 'a', creatable: 0, anomaly: true }] }
  get.mockResolvedValue({ data: response })
  await expect(cardApi.stockSummary('station/a', ['a/b', 'b c'])).resolves.toBe(response)
  expect(get).toHaveBeenCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/station%2Fa/stock-summary?cardDesignId=a%2Fb&cardDesignId=b+c',
  )
})

it('卡款默认正面显示、反面打印，两面可以独立清空或选作同一用途', () => {
  const photos = designPhotos()
  expect(photoInput(photos)).toEqual({
    frontImageAttachmentName: null,
    backImageAttachmentName: null,
    displaySide: 'FRONT',
    printSide: 'BACK',
  })
  photos.frontImage = { attachmentName: 'front', url: '/front.jpg', unavailableReason: null }
  photos.backImage = { attachmentName: 'back', url: null, unavailableReason: '无法读取' }
  photos.displaySide = 'BACK'
  expect(photoInput(photos)).toEqual({
    frontImageAttachmentName: 'front',
    backImageAttachmentName: 'back',
    displaySide: 'BACK',
    printSide: 'BACK',
  })
  photos.backImage = null
  expect(photoInput(photos)).toEqual({
    frontImageAttachmentName: 'front',
    backImageAttachmentName: null,
    displaySide: 'BACK',
    printSide: 'BACK',
  })
})

it.each([
  { qsl: false, eyeballOnline: false, eyeballOffline: false },
  { qsl: true, eyeballOnline: false, eyeballOffline: true },
])('卡款创建和更新保留独立可用类型、零总数和独立上架状态 %j', async (usages) => {
  const fields = {
    name: '测试卡',
    qsoCapacity: 4,
    totalQuantity: 0,
    usages,
    designVersion: null,
    enabled: true,
    frontImageAttachmentName: 'front-1',
    backImageAttachmentName: null,
    displaySide: 'BACK' as const,
    printSide: 'BACK' as const,
  }
  post.mockResolvedValue({ data: { cardDesignId: 'design-1', ...fields } })
  put.mockResolvedValue({ data: { cardDesignId: 'design-1', ...fields } })
  await cardApi.createDesign('radio/a', { requestId: 'request-1', ...fields })
  await cardApi.updateDesign('radio/a', 'design/1', { version: 3, ...fields })
  expect(post).toHaveBeenCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/radio%2Fa/carddesigns',
    { requestId: 'request-1', ...fields },
  )
  expect(put).toHaveBeenCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/radio%2Fa/carddesigns/design%2F1',
    { version: 3, ...fields },
  )
})

it('单张QSL与眼球建卡仅使用卡款和当前版本，不发送批次字段', async () => {
  post.mockResolvedValue({ data: { cardId: 'card-1' } })
  await cardApi.createCard('radio', {
    requestId: 'qsl-request',
    cardDesignId: 'design-1',
    designVersion: 3,
    qsoIds: ['qso-1'],
    qsoVersions: { 'qso-1': 2 },
  })
  await eyeballApi.createCard('radio', {
    requestId: 'eye-request',
    cardDesignId: 'design-2',
    designVersion: 4,
    exchangeId: 'exchange-1',
    exchangeVersion: 5,
  })
  expect(post.mock.calls.map((call) => call[1])).toEqual([
    {
      requestId: 'qsl-request',
      cardDesignId: 'design-1',
      designVersion: 3,
      qsoIds: ['qso-1'],
      qsoVersions: { 'qso-1': 2 },
    },
    {
      requestId: 'eye-request',
      cardDesignId: 'design-2',
      designVersion: 4,
      exchangeId: 'exchange-1',
      exchangeVersion: 5,
    },
  ])
})

it('单卡款库存保留服务端预占与负余量，不在前端重新计算或补零', async () => {
  const inventory = {
    cardDesignId: 'design-1',
    totalQuantity: 5,
    occupied: 4,
    qslOccupied: 2,
    onlineEyeballOccupied: 1,
    offlineEyeballOccupied: 1,
    reserved: 3,
    available: -2,
    creatable: 0,
    anomaly: true,
  }
  get.mockResolvedValue({ data: { items: [inventory] } })
  await expect(cardApi.designInventory('radio/a', 'design-1')).resolves.toEqual(inventory)
  expect(get).toHaveBeenCalledWith(
    '/apis/console.api.qsl.halo.run/v1alpha1/instances/radio%2Fa/stock-summary?cardDesignId=design-1',
  )
})

it.each([{ items: [] }, { items: [{ cardDesignId: 'other', available: 10 }] }])(
  '库存响应缺少目标卡款时明确失败，不把空结果或其他卡款当可用库存',
  async ({ items }) => {
    get.mockResolvedValue({ data: { items } })
    await expect(cardApi.designInventory('radio', 'design-1')).rejects.toThrow('卡款库存结果缺失')
  },
)

it('库存查询错误原样传播，不能按零库存成功', async () => {
  const error = new Error('inventory unavailable')
  get.mockRejectedValue(error)
  await expect(cardApi.designInventory('radio', 'design-1')).rejects.toBe(error)
})
