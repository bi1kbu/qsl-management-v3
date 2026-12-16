(() => {
  'use strict'
  const element = (id) => document.getElementById(id)
  const base = '/apis/api.qsl.halo.run/v1alpha1/receipt'
  const parts = window.location.hash.slice(1).split('/')
  const access = { parcelId: parts[0], groupId: parts[1], token: parts[2] }
  const validLink = parts.length === 3 && parts.every(Boolean)
  const hasFragment = window.location.hash.length > 1
  const params = new URLSearchParams(window.location.search)
  const legacyCardReference = ['cardId', 'cid'].some((key) => params.getAll(key).some((value) => value.trim()))
  const legacyNotice = '此旧版卡片链接已停用。请联系发卡方获取新版专属链接。'
  const confirmation = element('confirmation')
  const lookupForm = element('lookup-form')
  const timeMode = element('time-mode')
  const storageKey = 'qsl-management.time-display'
  let current
  let currentAccess
  let entry
  let busy = false
  let revision = 0
  try { timeMode.value = localStorage.getItem(storageKey) === 'local' ? 'local' : 'utc' } catch { /* Optional preference. */ }

  function text(tag, value, className) {
    const node = document.createElement(tag)
    node.textContent = value
    if (className) node.className = className
    return node
  }

  function showResult() {
    if (!current?.confirmedAt) return
    const zone = timeMode.value === 'local' ? Intl.DateTimeFormat().resolvedOptions().timeZone : 'UTC'
    const formatted = new Intl.DateTimeFormat('zh-CN', {
      timeZone: zone, year: 'numeric', month: '2-digit', day: '2-digit',
      hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
      timeZoneName: 'longOffset',
    }).format(new Date(current.confirmedAt))
    element('result').textContent = `已确认收到 · ${formatted}（${zone}）`
  }

  function closeConfirmation() {
    confirmation.hidden = true
    element('action').hidden = !current || !!current.confirmedAt
  }

  function clearCurrent() {
    current = undefined
    currentAccess = undefined
    element('content').hidden = true
    element('cards').replaceChildren()
    for (const id of ['sender', 'recipient', 'count', 'result', 'confirmation-summary']) element(id).textContent = ''
    closeConfirmation()
  }

  function render(value, credentials) {
    current = value
    currentAccess = credentials
    confirmation.hidden = true
    element('message').textContent = ''
    element('content').hidden = false
    element('retry').hidden = true
    element('sender').textContent = value.senderCallsign
    element('recipient').textContent = value.recipientCallsign
    element('count').textContent = `（${value.cards.length} 张）`
    element('resend-note').hidden = !value.hasSubsequentShipment
    element('resend-note').textContent = '本组有原卡曾安排后续寄送。本入口只确认原次寄送，后续包裹请使用对应的新链接。'
    element('cards').replaceChildren()
    for (const card of value.cards) {
      const section = text('section', '', 'card')
      section.append(text('p', card.cardId, 'card-id'))
      if (card.type === 'EYEBALL_ONLINE' || card.type === 'EYEBALL_OFFLINE') {
        section.append(text('p', card.type === 'EYEBALL_ONLINE' ? '线上眼球卡' : '线下眼球卡'))
        section.append(text('p', `交换时间（UTC）：${card.exchangeDate || '未记录'} ${card.exchangeTime || '未记录'}`))
        element('cards').append(section)
        continue
      }
      section.append(text('p', 'QSL 卡'))
      const table = document.createElement('table')
      const header = document.createElement('tr')
      for (const title of ['通联日期（UTC）', '模式', '波段']) header.append(text('th', title))
      const thead = document.createElement('thead')
      thead.append(header)
      table.append(thead)
      const tbody = document.createElement('tbody')
      for (const qso of card.qsos) {
        const row = document.createElement('tr')
        for (const value of [qso.qsoDate, qso.mode, qso.band]) row.append(text('td', value || '未记录'))
        tbody.append(row)
      }
      table.append(tbody)
      section.append(table)
      element('cards').append(section)
    }
    element('action').hidden = !!value.confirmedAt
    element('time-settings').hidden = !value.confirmedAt
    element('result').textContent = value.confirmedAt ? '' : '尚未确认收到'
    showResult()
  }

  async function request(action, payload) {
    const response = await fetch(`${base}/${action}`, {
      method: 'POST', credentials: 'omit', cache: 'no-store', referrerPolicy: 'no-referrer',
      headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(payload),
    })
    if (!response.ok) {
      const failure = new Error('Receipt request failed')
      failure.status = response.status
      throw failure
    }
    return response.json()
  }

  function failed(error, action) {
    clearCurrent()
    let message = '暂时无法完成，请重新读取后核对结果。'
    if (error?.status === 429) message = '操作较频繁，请稍后重新读取。'
    else if (error?.status === 400) message = action === 'entry'
      ? '发卡呼号设置无效，请联系发卡方。' : '请核对收件方呼号和虚拟包裹编号后重新读取。'
    else if (error?.status === 404) message = validLink
      ? legacyCardReference ? legacyNotice : '此确认入口不可用，请联系发卡方。'
      : action === 'entry' ? '当前没有可用的发卡呼号，请联系发卡方。'
        : '未找到可确认的卡片，请核对收件方呼号和虚拟包裹编号。'
    element('message').textContent = message
    element('retry').hidden = validLink && error?.status === 404
    element('retry').textContent = action === 'entry' ? '重新读取确认入口' : '重新读取卡片'
  }

  function setBusy(value) {
    busy = value
    for (const id of ['confirm', 'submit', 'cancel', 'retry', 'lookup', 'recipient-input', 'group-input']) {
      element(id).disabled = value
    }
  }

  async function load() {
    if (busy) return
    if (!validLink && (legacyCardReference || hasFragment)) {
      element('message').textContent = legacyCardReference ? legacyNotice : '此确认入口不可用，请使用完整的专属链接。'
      return
    }
    if (!validLink && entry && !lookupForm.reportValidity()) return
    const action = validLink ? 'view' : entry ? 'lookup' : 'entry'
    const payload = validLink ? access : entry
      ? { callsignId: entry.callsignId, recipientCallsign: element('recipient-input').value, groupId: element('group-input').value }
      : params.has('callsignId') ? { callsignId: params.get('callsignId') } : {}
    const requestRevision = ++revision
    clearCurrent()
    setBusy(true)
    element('retry').hidden = true
    element('message').textContent = action === 'entry' ? '正在读取确认入口…' : '正在读取本次卡片…'
    try {
      const value = await request(action, payload)
      if (requestRevision !== revision) return
      if (action === 'entry') {
        entry = value
        element('entry-sender').textContent = entry.callsign
        element('entry').hidden = false
        element('message').textContent = '请填写收件方呼号和虚拟包裹编号。'
      } else render(value, payload)
    } catch (error) {
      if (requestRevision === revision) failed(error, action)
    } finally { setBusy(false) }
  }

  lookupForm.addEventListener('submit', (event) => { event.preventDefault(); load() })
  for (const id of ['recipient-input', 'group-input']) element(id).addEventListener('input', () => {
    revision++
    clearCurrent()
    element('retry').hidden = true
    element('message').textContent = '请核对输入后重新读取本次卡片。'
  })

  element('confirm').addEventListener('click', () => {
    if (busy || !current || current.confirmedAt) return
    element('confirmation-summary').textContent =
      `来自 ${current.senderCallsign}，寄给 ${current.recipientCallsign}，共 ${current.cards.length} 张。`
    element('action').hidden = true
    confirmation.hidden = false
    // Keep the second confirmation beside its trigger, including in a tall article iframe.
    element('submit').focus({ preventScroll: true })
    confirmation.scrollIntoView({ block: 'nearest' })
  })
  element('cancel').addEventListener('click', () => {
    if (busy) return
    closeConfirmation()
    element('confirm').focus({ preventScroll: true })
  })
  element('submit').addEventListener('click', async () => {
    if (busy || !current || current.confirmedAt || confirmation.hidden) return
    const requestRevision = ++revision
    setBusy(true)
    element('message').textContent = '正在提交收件确认…'
    try {
      const value = await request(validLink ? 'confirm' : 'confirm-by-number', {
        ...currentAccess, acknowledgement: 'ALL_RECEIVED',
      })
      if (requestRevision === revision) render(value, currentAccess)
    } catch (error) {
      if (requestRevision === revision) failed(error, 'confirm')
    } finally {
      closeConfirmation()
      setBusy(false)
    }
  })
  element('retry').addEventListener('click', load)
  timeMode.addEventListener('change', () => {
    try { localStorage.setItem(storageKey, timeMode.value) } catch { /* Keep the current display usable. */ }
    showResult()
  })
  if (params.get('embed') === '1' && window.parent !== window) {
    document.body.classList.add('receipt-embed')
    const rawEmbedId = params.get('eid') || params.get('embedId') || ''
    const embedId = /^[A-Za-z0-9_-]{1,64}$/.test(rawEmbedId) ? rawEmbedId : 'qsl-receipt-default'
    const main = document.querySelector('main')
    const notifyHeight = () => window.parent.postMessage({
      type: 'qsl-card-height', embedId, height: Math.ceil(main.getBoundingClientRect().height),
    }, window.location.origin)
    if (window.ResizeObserver) new window.ResizeObserver(notifyHeight).observe(main)
    window.addEventListener('resize', notifyHeight)
    notifyHeight()
  }
  window.addEventListener('hashchange', () => window.location.reload())
  load()
})()
