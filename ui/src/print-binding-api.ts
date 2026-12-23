import { axiosInstance } from '@halo-dev/api-client'
import type { CardDesign, CardType, Page } from './card-api'
import { printInstancePath } from './print-file-api'

export type PrintDesign = Pick<
  CardDesign,
  | 'cardDesignId'
  | 'name'
  | 'qsoCapacity'
  | 'designVersion'
  | 'designLayoutKey'
  | 'enabled'
  | 'auditPending'
  | 'usages'
  | 'printImage'
  | 'printSide'
>

export interface PrintBinding {
  id: string
  callsignId: string
  cardDesignId: string
  cardType: CardType
  designLayoutKey: string
  templateId: string
  templateVersion: number | null
  templateRevision: string
  version: number
  state:
    | 'READY'
    | 'DESIGN_UNAVAILABLE'
    | 'TEMPLATE_UNAVAILABLE'
    | 'DESIGN_CHANGED'
    | 'TEMPLATE_CHANGED'
    | 'AUDIT_PENDING'
    | 'DELETED'
  deleted: boolean
  auditPending: boolean
  updatedBy: string
  updatedAt: string
}

interface PrintBindingList {
  canManage: boolean
  items: PrintBinding[]
}
export interface PrintBindingCatalog extends PrintBindingList {
  designs: PrintDesign[]
}

interface BindingTarget {
  templateId: string
  templateVersion: number
  designLayoutKey: string
}

export function printBindingApi(callsignId: string) {
  const scope = printInstancePath(callsignId)
  const base = `${scope}/template-bindings`
  const path = (item: PrintBinding) => `${base}/${encodeURIComponent(item.id)}`

  async function designs() {
    const items: PrintDesign[] = []
    for (let page = 1; ; page++) {
      const { data } = await axiosInstance.get<Page<PrintDesign>>(`${scope}/designs`, {
        params: { page, size: 100 },
      })
      items.push(...data.items)
      if (items.length >= data.total) return items
      if (!data.items.length || data.page !== page)
        throw new Error('卡款列表已变化，请刷新后重试。')
    }
  }

  return {
    async catalog(): Promise<PrintBindingCatalog> {
      const [bindings, list] = await Promise.all([
        axiosInstance.get<PrintBindingList>(base),
        designs(),
      ])
      return { ...bindings.data, designs: list }
    },
    async create(
      input: BindingTarget & { cardDesignId: string; cardType: CardType },
      requestId: string,
    ) {
      return (await axiosInstance.post<PrintBinding>(base, { requestId, ...input })).data
    },
    async update(item: PrintBinding, input: BindingTarget) {
      return (
        await axiosInstance.put<PrintBinding>(path(item), { version: item.version, ...input })
      ).data
    },
    async remove(item: PrintBinding) {
      return (
        await axiosInstance.post<PrintBinding>(`${path(item)}/delete`, { version: item.version })
      ).data
    },
    async retry(item: PrintBinding) {
      return (
        await axiosInstance.post<PrintBinding>(`${path(item)}/retry-audit`, {
          version: item.version,
        })
      ).data
    },
  }
}
