import { computed, onScopeDispose, ref } from 'vue'
import { referenceApi, type BasicProfileContact } from './reference-api'
import { requestFailure, type RequestFailure } from './request-failure'

const statusLabels: Record<BasicProfileContact['status'], string> = {
  CREATED: '已建档',
  UPDATED: '已补充邮箱',
  ALREADY_HAS_EMAIL: '已有邮箱，保留原值',
  DELETED: '档案已删除，需人工恢复',
  AUDIT_PENDING: '档案审计待补记',
  NOT_ELIGIBLE: '当前已无可读取的相关通联',
  QRZ_NOT_FOUND: 'QRZ 未找到此呼号',
  NO_EMAIL: 'QRZ 未取得邮箱',
  REVIEW_REQUIRED: '未取得唯一的 QRZ 正式邮箱，请人工核对',
  WEB_SESSION_EXPIRED: 'QRZ 网页会话已过期，请更新后重试',
}

interface BatchResult {
  subject: string
  message: string
  contact?: BasicProfileContact
  failure?: RequestFailure
  paused: boolean
}

export function useBasicProfileContactBatch(running = ref(false)) {
  const results = ref<BatchResult[]>([])
  const total = ref(0)
  const paused = computed(() => results.value.at(-1)?.paused ?? false)
  const saved = computed(
    () =>
      results.value.filter(
        ({ contact }) => contact?.status === 'CREATED' || contact?.status === 'UPDATED',
      ).length,
  )
  let active = true
  let cancelWait: (() => void) | undefined
  onScopeDispose(() => {
    active = false
    cancelWait?.()
  })

  function waitForNextQuery(seconds: number) {
    return new Promise<void>((resolve) => {
      const timer = setTimeout(() => {
        cancelWait = undefined
        resolve()
      }, seconds * 1000)
      cancelWait = () => {
        clearTimeout(timer)
        cancelWait = undefined
        resolve()
      }
    })
  }

  async function getContact(subject: string): Promise<BatchResult> {
    try {
      const contact = await referenceApi.saveBasicProfileContact(subject)
      const label = statusLabels[contact.status]
      const details = contact.profile ? ' · 地址资料待人工核对' : ''
      return {
        subject,
        message: (contact.email ? `${label} · ${contact.email}` : label) + details,
        contact,
        paused: contact.status === 'WEB_SESSION_EXPIRED',
      }
    } catch (error) {
      const failure = requestFailure(error)
      return {
        subject,
        message: failure.message,
        failure,
        paused:
          failure.forbidden || !failure.status || failure.status === 409 || failure.status >= 500,
      }
    }
  }

  async function run(
    subjects: readonly string[],
    interval: number,
    onResult: (result: BatchResult) => void,
  ) {
    if (running.value || !active) return
    running.value = true
    results.value = []
    total.value = subjects.length
    try {
      for (const [index, subject] of subjects.entries()) {
        if (index > 0 && interval > 0) await waitForNextQuery(interval)
        if (!active) return
        const result = await getContact(subject)
        if (!active) return
        results.value.push(result)
        onResult(result)
        if (result.paused) return
      }
    } finally {
      running.value = false
    }
  }

  return { running, results, total, paused, saved, run }
}
