(() => {
  'use strict'
  const element = (id) => document.getElementById(id)
  const base = '/apis/api.qsl.halo.run/v1alpha1/receipt'
  const parts = window.location.hash.slice(1).split('/')
  const access = { parcelId: parts[0], groupId: parts[1], token: parts[2] }
  const validLink = parts.length === 3 && parts.every(Boolean)
  const params = new URLSearchParams(window.location.search)
  const legacyCardReference = ['cardId', 'cid'].some((key) => params.getAll(key).some((value) => value.trim()))
  const legacyNotice = '此旧版卡片链接已停用。请联系发卡方获取新版专属链接。'
  const dialog = element('confirmation')
  const timeMode = element('time-mode')
  const storageKey = 'qsl-management.time-display'
  let current
  let busy = false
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

  function render(value) {
    current = value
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
      if (card.type === 'EYEBALL_ONLINE') {
        section.append(text('p', '线上眼球卡'))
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

  async function request(action, extra = {}) {
    const response = await fetch(`${base}/${action}`, {
      method: 'POST', credentials: 'omit', cache: 'no-store', referrerPolicy: 'no-referrer',
      headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ ...access, ...extra }),
    })
    if (!response.ok) {
      const failure = new Error(response.status === 404 ? '此确认入口不可用。' : '暂时无法完成，请重新读取后核对结果。')
      failure.status = response.status
      throw failure
    }
    return response.json()
  }

  function failed(error) {
    current = undefined
    element('content').hidden = true
    element('message').textContent = error.status === 404 && legacyCardReference
      ? legacyNotice : error instanceof Error ? error.message : '暂时无法读取，请稍后重试。'
    element('retry').hidden = error.status === 404
  }

  function setBusy(value) {
    busy = value
    for (const id of ['confirm', 'submit', 'cancel', 'retry']) element(id).disabled = value
  }

  async function load() {
    if (busy) return
    if (!validLink) {
      element('message').textContent = legacyCardReference ? legacyNotice : '此确认入口不可用，请使用完整的专属链接。'
      return
    }
    setBusy(true)
    element('message').textContent = '正在读取本次卡片…'
    try { render(await request('view')) } catch (error) { failed(error) } finally { setBusy(false) }
  }

  element('confirm').addEventListener('click', () => {
    if (busy || !current || current.confirmedAt) return
    element('confirmation-summary').textContent =
      `来自 ${current.senderCallsign}，寄给 ${current.recipientCallsign}，共 ${current.cards.length} 张。`
    dialog.showModal()
  })
  element('cancel').addEventListener('click', () => { if (!busy) dialog.close() })
  dialog.addEventListener('cancel', (event) => { if (busy) event.preventDefault() })
  element('submit').addEventListener('click', async () => {
    if (busy || !current || current.confirmedAt) return
    setBusy(true)
    try {
      render(await request('confirm', { acknowledgement: 'ALL_RECEIVED' }))
    } catch (error) {
      failed(error)
    } finally {
      dialog.close()
      setBusy(false)
    }
  })
  element('retry').addEventListener('click', load)
  timeMode.addEventListener('change', () => {
    try { localStorage.setItem(storageKey, timeMode.value) } catch { /* Keep the current display usable. */ }
    showResult()
  })
  window.addEventListener('hashchange', () => window.location.reload())
  load()
})()
