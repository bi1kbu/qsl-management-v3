(() => {
  'use strict'
  let active = false

  window.qslConfirm = ({ message, confirmLabel = '确认', cancelLabel = '取消', intent }) => {
    if (active) return Promise.resolve(false)

    const previousFocus = document.activeElement
    const dialog = document.createElement('dialog')
    dialog.className = 'qsl-confirm'
    dialog.dataset.intent = intent
    dialog.setAttribute('aria-labelledby', 'qsl-confirm-title')
    dialog.setAttribute('aria-describedby', 'qsl-confirm-message')
    const title = document.createElement('h2')
    title.id = 'qsl-confirm-title'
    title.className = 'qsl-confirm-title'
    title.textContent = confirmLabel
    const description = document.createElement('p')
    description.id = 'qsl-confirm-message'
    description.className = 'qsl-confirm-message'
    description.textContent = message
    const actions = document.createElement('div')
    actions.className = 'qsl-confirm-actions'
    const cancel = document.createElement('button')
    cancel.type = 'button'
    cancel.className = 'qsl-confirm-button'
    cancel.textContent = cancelLabel
    cancel.autofocus = true
    const confirm = document.createElement('button')
    confirm.type = 'button'
    confirm.className = 'qsl-confirm-button qsl-confirm-accept'
    confirm.textContent = confirmLabel
    actions.append(cancel, confirm)
    dialog.append(title, description, actions)

    return new Promise((resolve, reject) => {
      active = true
      let settled = false
      const finish = (accepted) => {
        if (settled) return
        settled = true
        if (dialog.open) dialog.close()
        dialog.remove()
        active = false
        if (previousFocus?.isConnected) previousFocus.focus()
        resolve(accepted)
      }
      cancel.addEventListener('click', () => finish(false))
      confirm.addEventListener('click', () => finish(true))
      dialog.addEventListener('cancel', (event) => {
        event.preventDefault()
        finish(false)
      })
      dialog.addEventListener('close', () => finish(false))
      try {
        document.body.append(dialog)
        dialog.showModal()
        cancel.focus()
      } catch (error) {
        settled = true
        dialog.remove()
        active = false
        reject(error)
      }
    })
  }
})()
