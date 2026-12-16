import type { PreissueInput } from './preissued-card-api'

const key = (username: string, callsignId: string) =>
  `qsl-preissued-batch:${JSON.stringify([username, callsignId])}`

export function readPreissuedBatch(
  username: string,
  callsignId: string,
): PreissueInput | undefined {
  const saved = sessionStorage.getItem(key(username, callsignId))
  if (!saved) return
  const value = JSON.parse(saved) as Partial<PreissueInput>
  if (
    typeof value.requestId !== 'string' ||
    !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(value.requestId) ||
    typeof value.cardDesignId !== 'string' ||
    !value.cardDesignId ||
    !Number.isSafeInteger(value.designVersion) ||
    Number(value.designVersion) < 0 ||
    !Number.isSafeInteger(value.quantity) ||
    Number(value.quantity) < 1 ||
    Number(value.quantity) > 100
  ) {
    throw new Error('本标签页保留的预制请求无法读取，请先核对原批次，勿重新预制整批。')
  }
  return value as PreissueInput
}

export function savePreissuedBatch(username: string, callsignId: string, input?: PreissueInput) {
  if (input) sessionStorage.setItem(key(username, callsignId), JSON.stringify(input))
  else sessionStorage.removeItem(key(username, callsignId))
}
