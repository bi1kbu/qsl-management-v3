import { computed, onScopeDispose, ref } from 'vue'
import {
  referenceApi,
  type AddressInput,
  type BasicProfileContact,
  type SharedProfile,
} from './reference-api'
import { requestFailure, writeFailure, type RequestFailure } from './request-failure'
import { createSubmission } from './submission'
import { postalAddressIssue } from './postal-address'

export function useProfileContactReview(
  subjects: readonly string[],
  cached: ReadonlyMap<string, BasicProfileContact>,
  intervalSeconds: number,
  onSessionExpired: () => void,
  onSaved: (subject: string) => void,
) {
  const index = ref(0)
  const subject = computed(() => subjects[index.value] ?? '')
  const finished = computed(() => index.value >= subjects.length)
  const busy = ref(false)
  const failure = ref<RequestFailure>()
  const needsReread = ref(false)
  const profileReady = ref(false)
  const contact = ref<BasicProfileContact>()
  const profile = ref<SharedProfile>()
  const form = ref(emptyAddress())
  const baseline = ref(JSON.stringify(form.value))
  const results = ref<Array<{ subject: string; message: string; saved: boolean }>>([])
  const submission = createSubmission()
  const dirty = computed(() => JSON.stringify(form.value) !== baseline.value)
  const blocked = computed(
    () =>
      !contact.value?.profile ||
      !profileReady.value ||
      Boolean(profile.value?.deleted || profile.value?.auditPending) ||
      Boolean(failure.value?.forbidden) ||
      needsReread.value,
  )
  const canSave = computed(
    () =>
      !busy.value &&
      !finished.value &&
      !blocked.value &&
      !postalAddressIssue(form.value) &&
      Boolean(form.value.recipient.trim() && form.value.addressLine2.trim()),
  )
  let active = true
  let lastQueryAt = 0
  let cancelWait: (() => void) | undefined
  let candidateLoaded = false
  onScopeDispose(() => {
    active = false
    cancelWait?.()
  })

  async function currentProfile() {
    const id = contact.value?.profileId ?? profile.value?.id
    if (id) return await referenceApi.profile(id)
    try {
      return await referenceApi.lookupProfile(subject.value)
    } catch (cause) {
      if (requestFailure(cause).status === 404) return undefined
      throw cause
    }
  }

  function fillCandidate() {
    const details = contact.value?.profile
    if (!details) return
    form.value = {
      recipient: details.recipient ?? '',
      country: details.country ?? '',
      addressLine1: '',
      addressLine2: details.address ?? '',
      postalCode: details.postalCode ?? '',
      phone: details.phone ?? '',
      email: contact.value?.email ?? profile.value?.email ?? '',
      instructions: details.instructions ?? '',
      source: details.source ?? '',
    }
    baseline.value = JSON.stringify(form.value)
    candidateLoaded = true
    submission.reset()
  }

  async function waitForQuery() {
    const remaining = lastQueryAt + intervalSeconds * 1000 - Date.now()
    if (remaining <= 0) return
    await new Promise<void>((resolve) => {
      const timer = setTimeout(() => {
        cancelWait = undefined
        resolve()
      }, remaining)
      cancelWait = () => {
        clearTimeout(timer)
        resolve()
      }
    })
  }

  async function load(force = false) {
    if (busy.value || finished.value || !active) return
    busy.value = true
    failure.value = undefined
    needsReread.value = false
    profileReady.value = false
    try {
      let found = force ? undefined : cached.get(subject.value)
      if (!found) {
        await waitForQuery()
        if (!active) return
        found = await referenceApi.saveBasicProfileContact(subject.value)
        lastQueryAt = Date.now()
      }
      if (!active) return
      contact.value = found
      if (found.status === 'WEB_SESSION_EXPIRED') {
        onSessionExpired()
        failure.value = { forbidden: false, message: 'QRZ 网页会话已过期，请更新会话后重新获取。' }
        return
      }
      if (found.status === 'NOT_ELIGIBLE') {
        failure.value = { forbidden: true, message: '当前已无可读取的相关通联。' }
        return
      }
      const current = await currentProfile()
      if (!active) return
      profile.value = current
      profileReady.value = true
      if (found.status === 'DELETED' || current?.deleted) {
        failure.value = { forbidden: false, message: '档案已删除，请先在档案详情中人工恢复。' }
        return
      }
      if (found.status === 'AUDIT_PENDING' || current?.auditPending) {
        failure.value = { forbidden: false, message: '档案审计待补记，请先处理后再核对。' }
        return
      }
      if (!found.profile) {
        failure.value = {
          forbidden: false,
          message:
            found.status === 'QRZ_NOT_FOUND'
              ? 'QRZ 未找到此呼号，可跳过或重新获取。'
              : '未取得 QRZ 地址资料，请核对查询结果后重试。',
        }
        return
      }
      fillCandidate()
    } catch (cause) {
      if (active) failure.value = requestFailure(cause)
    } finally {
      if (active) busy.value = false
    }
  }

  async function reread() {
    if (busy.value || !active) return
    busy.value = true
    profileReady.value = false
    try {
      const current = await currentProfile()
      if (!active) return
      profile.value = current
      profileReady.value = true
      needsReread.value = false
      if (!candidateLoaded && !dirty.value) fillCandidate()
      failure.value =
        current?.deleted || current?.auditPending
          ? {
              forbidden: false,
              message: current.deleted ? '档案已删除，不能保存。' : '档案审计待补记，不能保存。',
            }
          : undefined
    } catch (cause) {
      if (active) failure.value = requestFailure(cause)
    } finally {
      if (active) busy.value = false
    }
  }

  async function next() {
    index.value += 1
    contact.value = undefined
    profile.value = undefined
    profileReady.value = false
    candidateLoaded = false
    form.value = emptyAddress()
    baseline.value = JSON.stringify(form.value)
    failure.value = undefined
    needsReread.value = false
    submission.reset()
    if (!finished.value) await load()
  }

  async function skip() {
    if (busy.value || finished.value) return
    results.value.push({ subject: subject.value, saved: false, message: '已跳过' })
    await next()
  }

  async function save() {
    if (!canSave.value) return
    const currentSubject = subject.value
    const address: AddressInput & { version: number | null } = {
      ...form.value,
      version: profile.value?.version ?? null,
      country: form.value.country || null,
      addressLine1: form.value.addressLine1 || null,
      postalCode: form.value.postalCode || null,
      phone: form.value.phone || null,
      email: form.value.email || null,
      instructions: form.value.instructions || null,
      source: form.value.source || null,
      verifiedAt: null,
    }
    const body = { subject: currentSubject, profileId: profile.value?.id ?? null, address }
    busy.value = true
    failure.value = undefined
    let saved = false
    try {
      const updated = await referenceApi.completeProfileContact({
        ...body,
        requestId: submission.forBody(body),
      })
      if (!active) return
      results.value.push({
        subject: currentSubject,
        saved: true,
        message: updated.auditPending ? '地址已保存，审计待补记' : '地址已核对保存',
      })
      onSaved(currentSubject)
      saved = true
    } catch (cause) {
      if (active) {
        failure.value = writeFailure(cause)
        needsReread.value = failure.value.status === 409
      }
    } finally {
      if (active) busy.value = false
    }
    if (saved) await next()
  }

  return {
    index,
    subject,
    finished,
    busy,
    failure,
    needsReread,
    contact,
    profile,
    form,
    results,
    dirty,
    canSave,
    load,
    reread,
    save,
    skip,
  }
}

function emptyAddress() {
  return {
    recipient: '',
    country: '',
    addressLine1: '',
    addressLine2: '',
    postalCode: '',
    phone: '',
    email: '',
    instructions: '',
    source: '',
  }
}
