import { effectScope, nextTick, ref } from 'vue'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { useLiveUpdatePreference } from './use-live-update-preference'
import { useLiveUtcFields } from './use-live-utc-fields'

const preference = useLiveUpdatePreference()
let scope: ReturnType<typeof effectScope>

beforeEach(() => {
  vi.useFakeTimers()
  vi.setSystemTime(new Date('2026-11-26T23:59:59Z'))
  preference.setEnabled(false)
  scope = effectScope()
})

afterEach(() => {
  scope.stop()
  vi.useRealTimers()
})

it('tracks UTC across midnight without introducing a draft change, then freezes when switched off', async () => {
  const fields = ref({ date: '', time: '' })
  const live = scope.run(() =>
    useLiveUtcFields(
      () => fields.value,
      (date, time) => (fields.value = { date, time }),
      () => true,
    ),
  )!
  expect(fields.value).toEqual({ date: '', time: '' })

  live.setFollowing(true)
  await nextTick()
  expect(fields.value).toEqual({ date: '2026-11-26', time: '23:59:59' })
  await vi.advanceTimersByTimeAsync(1000)
  expect(fields.value).toEqual({ date: '2026-11-27', time: '00:00:00' })
  expect(live.draftFields()).toEqual({ date: '', time: '' })

  live.setFollowing(false)
  await vi.advanceTimersByTimeAsync(3000)
  expect(fields.value).toEqual({ date: '2026-11-27', time: '00:00:00' })
  expect(preference.enabled.value).toBe(false)
})

it('keeps the start date and time once a contact call is entered, even during an explicit update', async () => {
  preference.setEnabled(true)
  const fields = ref({ date: '', time: '' })
  const contactCall = ref('')
  const live = scope.run(() =>
    useLiveUtcFields(
      () => fields.value,
      (date, time) => (fields.value = { date, time }),
      () => !contactCall.value.trim(),
    ),
  )!
  await nextTick()
  expect(fields.value).toEqual({ date: '2026-11-26', time: '23:59:59' })

  contactCall.value = 'BI1SZB'
  await vi.advanceTimersByTimeAsync(3000)
  live.update()
  expect(fields.value).toEqual({ date: '2026-11-26', time: '23:59:59' })
  expect(preference.enabled.value).toBe(true)

  contactCall.value = ''
  await nextTick()
  expect(fields.value).toEqual({ date: '2026-11-27', time: '00:00:02' })
})

it('preserves a manual time and a failed submission until the user resumes or starts the next record', async () => {
  preference.setEnabled(true)
  const fields = ref({ date: '', time: '' })
  const editable = ref(true)
  const live = scope.run(() =>
    useLiveUtcFields(
      () => fields.value,
      (date, time) => (fields.value = { date, time }),
      () => editable.value,
    ),
  )!
  fields.value.time = '19:40'
  await vi.advanceTimersByTimeAsync(1000)
  expect(live.following.value).toBe(false)
  expect(live.paused.value).toBe(true)
  expect(preference.enabled.value).toBe(true)
  expect(fields.value).toEqual({ date: '2026-11-26', time: '19:40' })
  expect(live.draftFields()).toEqual(fields.value)

  live.setFollowing(true)
  expect(fields.value).toEqual({ date: '2026-11-27', time: '00:00:00' })
  live.pause()
  editable.value = false
  await vi.advanceTimersByTimeAsync(2000)
  editable.value = true
  await vi.advanceTimersByTimeAsync(1000)
  expect(fields.value.time).toBe('00:00:00')
  fields.value = { date: '', time: '' }
  live.reset()
  expect(fields.value).toEqual({ date: '2026-11-27', time: '00:00:03' })
  expect(live.draftFields()).toEqual({ date: '', time: '' })

  scope.stop()
  await vi.advanceTimersByTimeAsync(2000)
  expect(fields.value.time).toBe('00:00:03')
})

it('fills only the date of an authorized new record in a date-only form', async () => {
  preference.setEnabled(true)
  const date = ref('')
  const available = ref(false)
  const live = scope.run(() =>
    useLiveUtcFields(
      () => ({ date: date.value }),
      (today) => (date.value = today),
      () => available.value,
    ),
  )!
  expect(date.value).toBe('')
  available.value = true
  await nextTick()
  expect(date.value).toBe('2026-11-26')
  expect(live.draftFields()).toEqual({ date: '' })
  await vi.advanceTimersByTimeAsync(1000)
  expect(date.value).toBe('2026-11-27')
})
