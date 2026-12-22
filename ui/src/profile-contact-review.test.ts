import { afterEach, expect, it, vi } from 'vitest'
import { effectScope } from 'vue'
import {
  referenceApi,
  type BasicProfileContact,
  type QrzProfileDetails,
  type SharedProfile,
} from './reference-api'
import { useProfileContactReview } from './use-profile-contact-review'

afterEach(() => vi.restoreAllMocks())

const details: QrzProfileDetails = {
  recipient: 'Test Operator',
  country: 'China',
  address: '123 Test Road',
  postalCode: '100000',
  phone: null,
  instructions: null,
  source: 'QRZ.COM: https://www.qrz.com/db/BI1ABC',
  rawText: 'Test Operator\n123 Test Road\nChina',
  notices: [],
}
const addressOnly: BasicProfileContact = {
  status: 'NO_EMAIL',
  profileId: null,
  email: null,
  profile: details,
}
const existing: SharedProfile = {
  id: 'profile-1',
  subject: 'BI1ABC',
  note: null,
  email: 'saved@example.test',
  deleted: false,
  version: 7,
  auditPending: false,
  claimed: false,
  canDelete: true,
  canRetryAudit: true,
  candidates: [],
  addresses: [],
  defaultAddressId: null,
  createdBy: null,
  createdAt: null,
  updatedBy: null,
  updatedAt: null,
}
function httpError(status: number) {
  return { isAxiosError: true, response: { status, data: { message: `HTTP ${status}` } } }
}
function setup(cached = new Map<string, BasicProfileContact>()) {
  const scope = effectScope()
  const expired = vi.fn()
  const saved = vi.fn()
  const query = vi.spyOn(referenceApi, 'saveBasicProfileContact').mockResolvedValue(addressOnly)
  const lookup = vi.spyOn(referenceApi, 'lookupProfile').mockRejectedValue(httpError(404))
  const read = vi.spyOn(referenceApi, 'profile').mockResolvedValue(existing)
  const complete = vi.spyOn(referenceApi, 'completeProfileContact').mockResolvedValue(existing)
  const review = scope.run(() => useProfileContactReview(['BI1ABC'], cached, 0, expired, saved))!
  return { review, query, lookup, read, complete, expired, saved, scope }
}

it('只有网页地址、没有邮箱时，等待人工确认再一次创建档案和地址', async () => {
  const { review, query, complete, saved, scope } = setup()
  try {
    await review.load()
    expect(query).toHaveBeenCalledWith('BI1ABC')
    expect(complete).not.toHaveBeenCalled()
    expect(review.form.value).toMatchObject({ recipient: details.recipient, email: '' })
    expect(review.canSave.value).toBe(true)
    expect(review.form.value.addressLine1).toBe('')
    expect(review.form.value.addressLine2).toBe(details.address)
    review.form.value.addressLine1 = '北京市海淀区'
    review.form.value.addressLine2 = '人工核对后的详细地址'
    await review.save()
    expect(complete).toHaveBeenCalledWith({
      requestId: expect.any(String),
      subject: 'BI1ABC',
      profileId: null,
      address: {
        version: null,
        recipient: details.recipient,
        country: details.country,
        addressLine1: '北京市海淀区',
        addressLine2: '人工核对后的详细地址',
        postalCode: details.postalCode,
        phone: null,
        email: null,
        instructions: null,
        source: details.source,
        verifiedAt: null,
      },
    })
    expect(saved).toHaveBeenCalledWith('BI1ABC')
    expect(review.finished.value).toBe(true)
    expect(review.dirty.value).toBe(false)
  } finally {
    scope.stop()
  }
})

it('QRZ 多行地址保留原文，等人工整理为行政区和详细地址再提交', async () => {
  const { review, query, complete, scope } = setup()
  const address = 'Room  10\r\nTest Road\nHaidian'
  query.mockResolvedValueOnce({ ...addressOnly, profile: { ...details, address } })
  try {
    await review.load()
    expect(review.form.value).toMatchObject({ addressLine1: '', addressLine2: address })
    expect(review.canSave.value).toBe(false)
    await review.save()
    expect(complete).not.toHaveBeenCalled()
    review.form.value.addressLine1 = 'Haidian'
    review.form.value.addressLine2 = 'Room  10, Test Road'
    await review.save()
    expect(complete.mock.calls[0]![0].address).toMatchObject({
      addressLine1: 'Haidian',
      addressLine2: 'Room  10, Test Road',
    })
  } finally {
    scope.stop()
  }
})

it('复用基本建档网页资料但重新读取当前档案，版本冲突后保留填写并重新核对', async () => {
  const cached = new Map<string, BasicProfileContact>([
    ['BI1ABC', { ...addressOnly, status: 'ALREADY_HAS_EMAIL', profileId: existing.id }],
  ])
  const { review, query, read, complete, scope } = setup(cached)
  complete.mockRejectedValueOnce(httpError(409)).mockResolvedValue(existing)
  try {
    await review.load()
    expect(query).not.toHaveBeenCalled()
    expect(read).toHaveBeenCalledWith(existing.id)
    expect(review.form.value.email).toBe(existing.email)
    review.form.value.addressLine2 = '人工补全地址'
    await review.save()
    expect(review.finished.value).toBe(false)
    expect(review.form.value.addressLine2).toBe('人工补全地址')
    expect(review.needsReread.value).toBe(true)
    expect(review.canSave.value).toBe(false)
    expect(complete.mock.calls[0]![0].address.version).toBe(7)

    read.mockResolvedValue({ ...existing, version: 8 })
    await review.reread()
    expect(review.form.value.addressLine2).toBe('人工补全地址')
    expect(review.canSave.value).toBe(true)
    await review.save()
    expect(complete.mock.calls[1]![0].address.version).toBe(8)
    expect(complete.mock.calls[1]![0].requestId).not.toBe(complete.mock.calls[0]![0].requestId)
  } finally {
    scope.stop()
  }
})

it('保存结果不明时保留输入，同内容重试沿用请求标识', async () => {
  const { review, complete, scope } = setup()
  complete.mockRejectedValueOnce(httpError(503)).mockResolvedValue(existing)
  try {
    await review.load()
    review.form.value.instructions = '请使用挂号信'
    await review.save()
    expect(review.form.value.instructions).toBe('请使用挂号信')
    expect(review.failure.value?.message).toContain('保存结果尚未确认')
    expect(review.dirty.value).toBe(true)
    await review.save()
    expect(complete.mock.calls[1]![0]).toEqual(complete.mock.calls[0]![0])
  } finally {
    scope.stop()
  }
})

it('当前档案读取失败不得按新档案保存，重新读取后可继续核对', async () => {
  const { review, lookup, complete, scope } = setup()
  lookup.mockRejectedValueOnce(httpError(503)).mockResolvedValue(existing)
  try {
    await review.load()
    review.form.value.recipient = '手工输入'
    review.form.value.addressLine2 = '手工地址'
    expect(review.canSave.value).toBe(false)
    await review.save()
    expect(complete).not.toHaveBeenCalled()
    await review.reread()
    expect(review.profile.value?.id).toBe(existing.id)
    expect(review.form.value.addressLine2).toBe('手工地址')
    expect(review.canSave.value).toBe(true)
  } finally {
    scope.stop()
  }
})

it('会话过期和已删除档案均不能确认保存，允许跳过结束', async () => {
  const { review, query, complete, expired, scope } = setup()
  query.mockResolvedValueOnce({ status: 'WEB_SESSION_EXPIRED', profileId: null, email: null })
  try {
    await review.load()
    expect(expired).toHaveBeenCalledOnce()
    expect(review.canSave.value).toBe(false)
    query.mockResolvedValue({ ...addressOnly, profileId: existing.id })
    vi.mocked(referenceApi.profile).mockResolvedValue({ ...existing, deleted: true })
    await review.load(true)
    expect(review.failure.value?.message).toContain('档案已删除')
    await review.save()
    expect(complete).not.toHaveBeenCalled()
    await review.skip()
    expect(review.finished.value).toBe(true)
    expect(review.results.value).toEqual([{ subject: 'BI1ABC', saved: false, message: '已跳过' }])
  } finally {
    scope.stop()
  }
})
