import type { ReceivedImageInput, ReceivedImageView } from './received-api'
export interface ReceivedImageDraft {
  input: ReceivedImageInput
  view: ReceivedImageView
}
export function receivedImageDrafts(images: ReceivedImageView[]): ReceivedImageDraft[] {
  return images.map((view) => ({
    input: {
      attachmentName: view.reference.attachmentName,
      side: view.reference.side,
      purpose: view.reference.purpose,
    },
    view,
  }))
}
export function receivedImageInputs(images: ReceivedImageDraft[]): ReceivedImageInput[] {
  return images.map((image) => ({ ...image.input, purpose: image.input.purpose || null }))
}
export function receivedImageSideText(side: ReceivedImageInput['side']): string {
  return { FRONT: '正面', BACK: '反面', OTHER: '其他' }[side]
}
