import type { CardDesign, CardImage, CardSide } from './card-api'

export const photoSides = [
  { key: 'frontImage', value: 'FRONT', label: '正面' },
  { key: 'backImage', value: 'BACK', label: '反面' },
] as const

type Photo = Pick<CardImage, 'attachmentName' | 'url' | 'unavailableReason'>
export interface CardDesignPhotos {
  frontImage: Photo | null
  backImage: Photo | null
  displaySide: CardSide
  printSide: CardSide
}

export function designPhotos(design?: CardDesign): CardDesignPhotos {
  return {
    frontImage: design?.frontImage ?? null,
    backImage: design?.backImage ?? null,
    displaySide: design?.displaySide ?? 'FRONT',
    printSide: design?.printSide ?? 'BACK',
  }
}

export function photoInput(photos: CardDesignPhotos) {
  return {
    frontImageAttachmentName: photos.frontImage?.attachmentName ?? null,
    backImageAttachmentName: photos.backImage?.attachmentName ?? null,
    displaySide: photos.displaySide,
    printSide: photos.printSide,
  }
}
