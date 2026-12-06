(() => {
  'use strict'

  const base = '/apis/api.qsl.halo.run/v1alpha1/public-card-query'
  const size = 20
  const params = new URLSearchParams(window.location.search)
  const queryParam = (name, alias) => params.get(name)?.trim() || (alias && params.get(alias)?.trim()) || ''
  const statistics = ['cardTotal', 'qsoTotal', 'eyeballTotal', 'sentTotal', 'pendingSendTotal', 'deliverySignedTotal', 'receivedTotal']
  const types = new Map([
    ['QSL', 'QSL 卡'], ['EYEBALL_ONLINE', '线上眼球卡'], ['EYEBALL_OFFLINE', '线下眼球卡'],
  ])
  const deliveries = new Map([
    ['UNPACKED', '未打包'], ['AWAITING_DISPATCH', '待投递'], ['DISPATCHED', '已投递，待签收'],
    ['RECEIVED', '对方已签收'], ['OPERATION_PENDING', '寄送状态待核对'], ['WAITING_RESEND', '已取回待重寄'],
    ['VOIDED', '已作废'], ['OFFLINE_PENDING', '待面交'], ['OFFLINE_UNKNOWN', '面交状态未知'], ['HANDED_OVER', '已面交'],
  ])
  const el = (id) => document.getElementById(id)
  const input = el('search-call')
  const text = (value) => typeof value === 'string' && value.trim() ? value : '—'
  const yesNo = (value) => value === true ? '是' : value === false ? '否' : '未知'
  let callsignId
  let activeCall
  let pageResults
  let requestGeneration = 0
  let loading = false

  function status(id, message, error = false) {
    const element = el(id)
    element.textContent = message
    element.classList.toggle('error', error)
    element.hidden = !message
  }

  async function request(action, body) {
    const response = await fetch(`${base}/${action}`, {
      method: 'POST', credentials: 'omit', cache: 'no-store', referrerPolicy: 'no-referrer',
      headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
    })
    if (response.ok) return response.json()
    const result = [400, 429].includes(response.status) ? await response.json().catch(() => null) : null
    const failure = new Error(typeof result?.message === 'string' ? result.message : '')
    failure.status = response.status
    throw failure
  }

  const isUnavailable = (error) => [403, 404].includes(error.status)
  function errorText(error, fallback) {
    if (error.status === 429) return error.message || '查询过于频繁，请稍后再试。'
    if (error.status === 400) return error.message || '查询条件无效，请核对后重试。'
    return fallback
  }

  function showEntryFailure(error) {
    callsignId = undefined
    el('query-content').hidden = true
    for (const key of statistics) el(key).textContent = ''
    el('query-station').textContent = ''
    el('query-station').hidden = true
    el('entry-retry').hidden = false
    const unavailable = isUnavailable(error)
    status('entry-status', unavailable ? '此呼号的公开查询暂未开放。'
      : errorText(error, '查询入口暂时无法读取，请稍后重试。'), !unavailable)
  }

  function renderStatistics(summary) {
    if (!statistics.every((key) => Number.isSafeInteger(summary?.[key]) && summary[key] >= 0)) {
      throw new Error('Invalid public statistics')
    }
    for (const key of statistics) el(key).textContent = String(summary[key])
    for (const key of ['sentTotal', 'pendingSendTotal', 'deliverySignedTotal']) {
      el(`${key}-progress`).value = summary.cardTotal ? Math.min(1, summary[key] / summary.cardTotal) : 0
    }
  }

  function row(values) {
    const row = document.createElement('tr')
    for (const value of values) {
      const cell = document.createElement('td')
      cell.textContent = String(value)
      row.append(cell)
    }
    return row
  }

  function qsoRow({ fields }, number) {
    const operation = [fields.freq, fields.band, fields.mode].filter((value) => value != null && value !== '')
    return row([
      `${number}\n${text(fields.stationCallsign)} → ${text(fields.call)}`,
      text(fields.qsoDate), text(fields.timeOn), operation.join(' / ') || '—', text(fields.qth),
    ])
  }

  function cardRow(card) {
    return row([
      text(card.id), types.get(card.type) || '未知', yesNo(card.sent), yesNo(card.received),
      yesNo(card.receiptConfirmed), text(card.createdDate), deliveries.get(card.delivery) || '未知',
    ])
  }

  const pageCount = (page) => Math.ceil(page.total / page.size)

  function renderPage(prefix, page, renderRow, emptyMessage = '') {
    const rows = page ? page.items.map((item, index) => renderRow(item, (page.page - 1) * page.size + index + 1)) : []
    const current = page?.page ?? 0
    const pages = page ? pageCount(page) : 0
    const unavailablePage = pages > 0 && current > pages
    const showPages = pages > 1 || unavailablePage
    const message = unavailablePage ? '当前页已无记录，请返回上一页。' : emptyMessage
    el(`${prefix}-rows`).replaceChildren(...rows)
    el(`${prefix}-table`).hidden = rows.length === 0
    status(`${prefix}-empty`, rows.length ? '' : message)
    el(`${prefix}-pages`).hidden = !showPages
    const pageLabel = unavailablePage ? `共 ${pages} 页` : `第 ${current} / ${pages} 页`
    el(`${prefix}-page`).textContent = showPages ? pageLabel : ''
    el(`${prefix}-previous`).disabled = loading || !showPages || current <= 1
    el(`${prefix}-next`).disabled = loading || !showPages || current >= pages
  }

  function clearResults(message = '') {
    pageResults = undefined
    renderPage('qso', null, qsoRow, message)
    renderPage('card', null, cardRow, message)
  }

  function checkedPage(result) {
    if (!Array.isArray(result?.items) || !Number.isSafeInteger(result.page) || result.page < 1
      || !Number.isSafeInteger(result.size) || result.size < 1
      || !Number.isSafeInteger(result.total) || result.total < 0) {
      throw new Error('Invalid public result page')
    }
    return result
  }

  async function search(call, qsoPage, cardPage, newSearch = false) {
    const generation = ++requestGeneration
    if (newSearch) clearResults()
    loading = true
    el('query-results').setAttribute('aria-busy', 'true')
    for (const prefix of ['qso', 'card']) {
      el(`${prefix}-previous`).disabled = true
      el(`${prefix}-next`).disabled = true
    }
    status('search-status', `正在查询 ${call}…`)
    try {
      const result = await request('records', { callsignId, call, qsoPage, cardPage, size })
      if (generation !== requestGeneration) return
      const resolvedCall = result?.call
      if (typeof resolvedCall !== 'string' || !resolvedCall.trim()) {
        throw new Error('Invalid public query callsign')
      }
      const qsos = checkedPage(result.qsos)
      const cards = checkedPage(result.cards)
      loading = false
      renderPage('qso', qsos, qsoRow, '未查询到通联记录。')
      renderPage('card', cards, cardRow, '未查询到卡片记录。')
      pageResults = { qso: qsos, card: cards }
      activeCall = resolvedCall
      if (input.value === call) input.value = resolvedCall
      status('search-status', `${resolvedCall} 有 ${qsos.total} 条通联记录、${cards.total} 张卡片。`)
    } catch (error) {
      if (generation !== requestGeneration) return
      clearResults()
      if (isUnavailable(error)) showEntryFailure(error)
      else status('search-status', errorText(error, '查询失败，请稍后重试。'), true)
    } finally {
      if (generation === requestGeneration) {
        loading = false
        el('query-results').setAttribute('aria-busy', 'false')
      }
    }
  }

  function advance(prefix, offset) {
    if (!callsignId || loading || !pageResults) return
    const page = pageResults[prefix]
    const pages = pageCount(page)
    const requested = page.page + offset
    const next = offset < 0 ? Math.min(requested, pages) : requested
    if (next < 1 || next > pages) return
    void search(activeCall, prefix === 'qso' ? next : pageResults.qso.page,
      prefix === 'card' ? next : pageResults.card.page)
  }

  async function loadEntry() {
    el('entry-retry').hidden = true
    status('entry-status', '正在读取查询入口…')
    try {
      const result = await request('entry', { callsignId: queryParam('callsignId') || null })
      if (typeof result.callsignId !== 'string' || !result.callsignId.trim() || typeof result.call !== 'string') {
        throw new Error('Invalid public query entry')
      }
      renderStatistics(result.summary)
      callsignId = result.callsignId
      el('query-station').textContent = `本站呼号 ${result.call}`
      el('query-station').hidden = false
      el('query-content').hidden = false
      status('entry-status', '')
      status('search-status', '')
      const prefill = input.value.trim()
      if (prefill) void search(prefill, 1, 1, true)
      else clearResults('请输入呼号后开始查询。')
    } catch (error) {
      showEntryFailure(error)
    }
  }

  const prefill = queryParam('callSign', 'cs')
  if (prefill.length <= input.maxLength) input.value = prefill
  el('search-form').addEventListener('submit', (event) => {
    event.preventDefault()
    if (!callsignId) return
    const call = input.value.trim()
    input.value = call
    if (call) {
      void search(call, 1, 1, true)
    } else {
      ++requestGeneration
      loading = false
      el('query-results').setAttribute('aria-busy', 'false')
      clearResults('请输入呼号后开始查询。')
      status('search-status', '')
    }
  })
  el('entry-retry').addEventListener('click', loadEntry)
  for (const prefix of ['qso', 'card']) {
    el(`${prefix}-previous`).addEventListener('click', () => advance(prefix, -1))
    el(`${prefix}-next`).addEventListener('click', () => advance(prefix, 1))
  }

  if (['1', 'true', 'yes'].includes(queryParam('embed').toLowerCase())) {
    document.body.classList.add('query-embed')
    if (window.parent !== window) {
      const embed = queryParam('embedId', 'eid')
      const embedId = /^[A-Za-z0-9_-]{1,64}$/.test(embed) ? embed : 'qsl-card-default'
      const page = el('query-page')
      let previousHeight = 0
      function notifyHeight() {
        const height = Math.ceil(page.getBoundingClientRect().height)
        if (height === previousHeight) return
        previousHeight = height
        window.parent.postMessage({ type: 'qsl-card-height', embedId, height }, window.location.origin)
      }
      if (window.ResizeObserver) new window.ResizeObserver(notifyHeight).observe(page)
      window.addEventListener('load', notifyHeight)
      window.addEventListener('resize', notifyHeight)
    }
  }

  void loadEntry()
})()
