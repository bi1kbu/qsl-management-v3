interface PostalAddress {
  addressLine1: string | null
  addressLine2: string | null
}

export function postalAddressText(address: PostalAddress, separator = '\n') {
  return [address.addressLine1, address.addressLine2].filter(Boolean).join(separator)
}

export function hasPostalLineBreak(text: string) {
  return /[\r\n\v\f\u0085\u2028\u2029]/.test(text)
}

export function postalPasteIssue(text: string) {
  if (hasPostalLineBreak(text.trim()))
    return '粘贴内容包含多行，请将国家或地区、行政区和详细地址分栏粘贴。'
}

export function postalAddressIssue(address: PostalAddress) {
  if (hasPostalLineBreak(address.addressLine2 ?? ''))
    return '带入的地址含换行，请将行政区填到第一行，并将第二行整理为单行。'
  if (
    (address.addressLine1?.trim().length ?? 0) + (address.addressLine2?.trim().length ?? 0) >
    2000
  )
    return '两行地址合计不能超过 2000 个字符。'
}
