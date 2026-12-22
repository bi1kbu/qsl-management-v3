import { bindPostalSuggestions } from './postal-suggestions.js?v=@qslPluginVersion@'

const message = '请将国家或地区、行政区、街道门牌分别粘贴到对应栏。'
  + (document.body.dataset.kind === 'QSL' ? '\nPaste country, administrative area and street address separately.' : '')

// 单行输入框会在 input 事件前删除换行，先拦截以免两行被无声拼接。
for (const prefix of ['', 'proposal-']) {
  for (const field of ['country', 'address-line1', 'address-line2']) {
    const input = document.getElementById(prefix + field)
    input.addEventListener('paste', (event) => {
      const value = event.clipboardData?.getData('text/plain') || ''
      if (!/[\r\n\v\f\u0085\u2028\u2029]/.test(value.trim())) return
      event.preventDefault()
      input.setCustomValidity(message)
      input.reportValidity()
      input.setCustomValidity('')
    })
  }
  bindPostalSuggestions(document.getElementById(prefix + 'country'), document.getElementById(prefix + 'address-line1'))
}
