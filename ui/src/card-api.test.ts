import { beforeEach, expect, it, vi } from 'vitest'
import { axiosInstance } from '@halo-dev/api-client'
import { cardApi } from './card-api'
import { emptyQso } from './qso-form'

vi.mock('@halo-dev/api-client', () => ({ axiosInstance: { get: vi.fn(), put: vi.fn() } }))
const get = vi.mocked(axiosInstance.get)
const put = vi.mocked(axiosInstance.put)

beforeEach(() => {
  get.mockReset()
  put.mockReset()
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
    batchId: 'batch-1',
    stage: 'MADE',
    released: false,
    delivery: 'OPERATION_PENDING',
  })
  expect(get).toHaveBeenCalledWith(
    `/apis/console.api.qsl.halo.run/v1alpha1/instances/station%2Fa${suffix}`,
    {
      params: {
        cardDesignId: 'design-1',
        batchId: 'batch-1',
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
