(() => {
  'use strict'
  const el = (id) => document.getElementById(id)
  const kind = document.body.dataset.kind
  const online = kind === 'EYEBALL'
  const base = '/apis/api.qsl.halo.run/v1alpha1/public-applications'
  const params = new URLSearchParams(window.location.search)
  const embed = online && ['1', 'true', 'yes'].includes((params.get('embed') || '').toLowerCase())
  const rawEmbedId = params.get('embedId') || params.get('eid') || ''
  const embedId = /^[A-Za-z0-9_-]{1,64}$/.test(rawEmbedId) ? rawEmbedId : 'qsl-exchange-default'
  let entry
  let busy = false
  let done = false
  let designs = []
  let designsLoading = false
  let selections = new Map()
  let qsos = []
  let qsoPage = 1
  let qsoOrder = 'DESC'
  let qsoTotal = 0
  let qsoCall = ''
  let qsoLoading = false
  let qsoRequest = 0
  let onlineCallCheck
  let bureausLoading = false
  let bureauPage = 1
  let bureauTotal = 0
  let bureauQuery = ''
  let selectedBureau = ''
  let choiceReadRevision = 0
  let identity
  let proof
  let submittedFingerprint
  let pendingCommand
  let baseline = ''
  let pageGeneration = 0
  const textValue = (id) => el(id).value.trim()
  const optional = (id) => textValue(id) || null
  const call = () => textValue('call')
  const words = (zh, en) => online ? zh : `${zh}\n${en}`

  function text(tag, value, className) {
    const node = document.createElement(tag)
    node.textContent = value
    if (className) node.className = className
    return node
  }
  function status(id, message, error = false, success = false) {
    el(id).textContent = message
    el(id).classList.toggle('error', error)
    el(id).classList.toggle('success', success)
    height()
  }
  function bilingual(node, zh, en) {
    if (online) node.textContent = zh
    else { node.classList.add('bilingual'); node.append(text('span', zh, 'zh'), text('span', en, 'en')) }
    return node
  }
  function height() {
    if (!embed || window.parent === window) return
    window.parent.postMessage({ type: 'qsl-card-height', embedId, height: Math.max(document.body.scrollHeight, document.documentElement.scrollHeight) }, '*')
  }
  function time(value) {
    const date = new Date(value)
    return typeof value === 'string' && value.endsWith('Z') && Number.isFinite(date.getTime())
      ? date.toISOString().replace('T', ' ').replace(/\.\d+Z$/, ' UTC') : words('时间待核对', 'Time unavailable')
  }
  async function request(action, body) {
    const response = await fetch(`${base}/${action}`, {
      method: 'POST', credentials: 'omit', cache: 'no-store', referrerPolicy: 'no-referrer',
      headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
    })
    if (!response.ok) {
      let message = words('暂时无法完成，请稍后核对结果。', 'Temporarily unavailable. Please check the result later.')
      let cooldown
      let reviewPending = false
      if ([400, 404, 409, 429, 503].includes(response.status)) {
        const result = await response.json().catch(() => undefined)
        if (response.status !== 503 && typeof result?.message === 'string') message = result.message
        reviewPending = response.status === 503 && result?.code === 'APPLICATION_REVIEW_PENDING'
        if (response.status === 429 && result?.code === 'APPLICATION_COOLDOWN') {
          cooldown = {
            code: result.code,
            retryAt: typeof result.retryAt === 'string' && result.retryAt.endsWith('Z')
              && Number.isFinite(new Date(result.retryAt).getTime()) ? result.retryAt : null,
            retryAfterSeconds: Number.isSafeInteger(result.retryAfterSeconds) && result.retryAfterSeconds >= 0
              ? result.retryAfterSeconds : null,
          }
        }
      }
      const failure = new Error(message)
      failure.status = response.status
      if (cooldown) Object.assign(failure, cooldown)
      if (reviewPending) failure.code = 'APPLICATION_REVIEW_PENDING'
      throw failure
    }
    return response.json()
  }
  function failure(error) {
    return error?.status ? error.message : words('暂时无法完成，请稍后重试。', 'Temporarily unavailable. Please try again later.')
  }
  function updateControls() {
    el('fields').disabled = !entry || busy || done || !!pendingCommand
    el('reload-entry').disabled = busy || !!pendingCommand || done
    el('reload-designs').disabled = designsLoading || busy || !!pendingCommand
    el('submit').disabled = designsLoading || qsoLoading || bureausLoading
    el('verify-submission').hidden = !pendingCommand
    el('verify-submission').disabled = busy
    el('bureau-search').disabled = bureausLoading
    el('bureau-previous').disabled = bureausLoading || bureauPage <= 1
    el('bureau-next').disabled = bureausLoading || bureauPage * 20 >= bureauTotal
    if (!online) {
      el('qso-search').disabled = qsoLoading
      el('qso-previous').disabled = qsoLoading || qsoPage <= 1
      el('qso-next').disabled = qsoLoading || qsoPage * 20 >= qsoTotal
      el('qso-sort-date').disabled = qsoLoading || !qsoCall
      const available = qsos.filter(item => item.canApply)
      const chosen = available.filter(item => selections.has(item.ref)).length
      const selectPage = el('qso-select-page')
      selectPage.checked = chosen > 0 && chosen === available.length
      selectPage.indeterminate = chosen > 0 && chosen < available.length
      selectPage.disabled = qsoLoading || available.length === 0
      el('qso-date-header').setAttribute('aria-sort', qsoOrder === 'ASC' ? 'ascending' : 'descending')
      el('qso-date-arrow').textContent = qsoOrder === 'ASC' ? '↑' : '↓'
    }
  }
  function resetIdentity(message = '') {
    identity = undefined
    proof = undefined
    submittedFingerprint = undefined
    el('email-code').value = ''
    status('verification-status', message)
  }
  function ensureIdentity() {
    const email = textValue('email')
    if (identity && identity.email === email) return identity
    const bytes = new Uint8Array(32)
    crypto.getRandomValues(bytes)
    const progressToken = btoa(String.fromCharCode(...bytes)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
    identity = { email, requestId: crypto.randomUUID(), progressToken }
    return identity
  }
  function identityFailure() {
    status('submit-status', words('当前浏览器无法安全提交，请使用 HTTPS 链接或联系办理人员。', 'Secure submission is unavailable. Use HTTPS or contact the station.'), true)
  }
  function onActualInput() {
    if (pendingCommand || done) return
    if (identity && identity.email !== textValue('email')) resetIdentity(words('邮箱已修改，请重新验证。', 'Email changed. Verify the new address.'))
    else if (submittedFingerprint && fingerprint() !== submittedFingerprint) resetIdentity(entry?.verificationRequired
      ? words('已修改原提交内容，请重新验证邮箱后提交新申请。', 'The original submission changed. Verify your email before submitting again.') : '')
  }
  async function loadEntry() {
    if (busy || pendingCommand || done) return
    if (entry && fingerprint() !== baseline && !await window.qslConfirm({
      message: words('重新读取会清空当前选项，是否继续？', 'Reloading will clear the current selections. Continue?'),
      confirmLabel: words('重新读取', 'Reload'), cancelLabel: words('取消', 'Cancel'), intent: 'discard'
    })) return
    if (busy || pendingCommand || done) return
    busy = true
    pageGeneration++
    qsoRequest++
    qsoLoading = false
    bureausLoading = false
    designsLoading = false
    updateControls()
    status('page-status', words('正在读取申请入口…', 'Loading the application form...'))
    try {
      const result = await request('entry', { callsignId: params.get('callsignId') || null, kind })
      if (typeof result?.callsignId !== 'string' || !result.callsignId || typeof result.call !== 'string'
        || typeof result.verificationRequired !== 'boolean') throw new Error('Invalid entry response')
      entry = result
      if (online) resetOnlineCall()
      selections.clear()
      selectedBureau = ''
      qsos = []
      qsoCall = ''
      qsoPage = 1
      qsoTotal = 0
      bureauPage = 1
      bureauTotal = 0
      bureauQuery = ''
      el('bureau-options').replaceChildren()
      el('bureau-page').textContent = ''
      el('bureau-selected').textContent = ''
      resetIdentity()
      el('station').textContent = words(`申请所属呼号：${entry.call}`, `Station: ${entry.call}`)
      el('verification').hidden = !entry.verificationRequired
      el('verification').disabled = !entry.verificationRequired
      if (online) el('design-limit').textContent = `（最多 ${entry.maxEyeballDesigns} 种，每款一张）`
      status('page-status', '')
      if (!online) renderQsos()
      await loadDesigns(true)
      baseline = fingerprint()
    } catch (error) {
      entry = undefined
      status('page-status', failure(error), true)
    } finally { busy = false; updateControls(); height() }
  }
  function safeImage(url) {
    if (typeof url !== 'string' || !url) return undefined
    try { const parsed = new URL(url, window.location.href); return ['http:', 'https:'].includes(parsed.protocol) ? parsed.href : undefined } catch { return undefined }
  }
  function designOption(design, chosen, choose, disabled, radioName) {
    const label = text('label', '', online ? 'qsl-card-version-option' : 'card-version-option')
    label.classList.toggle('selected', chosen)
    label.classList.toggle('disabled', disabled)
    const input = document.createElement('input')
    input.type = online ? 'checkbox' : 'radio'
    input.className = online ? '' : 'card-version-radio'
    input.name = radioName
    input.checked = chosen
    input.disabled = disabled
    input.addEventListener('change', () => choose(input.checked))
    const preview = text('span', '', online ? 'qsl-card-version-image' : 'card-version-preview')
    const imageUrl = safeImage(design.image?.url)
    if (imageUrl) {
      const image = document.createElement('img')
      image.src = imageUrl
      image.alt = design.name
      image.loading = 'lazy'
      image.referrerPolicy = 'no-referrer'
      image.addEventListener('load', height)
      image.addEventListener('error', () => { preview.replaceChildren(text('span', words('图片暂不可用', 'Preview unavailable'))); height() })
      preview.append(image)
    } else preview.append(text('span', design.image?.unavailableReason || words('暂无图片', 'No Preview'), online ? '' : 'card-version-preview-empty'))
    const info = text('span', '', online ? '' : 'card-version-meta')
    info.append(text(online ? 'p' : 'strong', `${design.name}${design.version ? ` · ${design.version}` : ''}`, online ? 'qsl-card-version-title' : 'card-version-name'))
    info.append(bilingual(text('p', '', online ? 'qsl-card-version-meta' : 'card-version-remaining'), `剩余可用：${design.available}${online ? '' : ` · 每卡容量：${design.capacity} 条QSO`}`, `Available: ${design.available} · Capacity: ${design.capacity} QSOs`))
    label.append(input, preview, info)
    return label
  }
  function renderOnlineDesigns() {
    el('design-options').replaceChildren()
    for (const design of designs) {
      const chosen = selections.has(design.ref)
      el('design-options').append(designOption(design, chosen, checked => {
        if (checked) selections.set(design.ref, { designRef: design.ref, qsoRef: null, name: design.name })
        else selections.delete(design.ref)
        onActualInput()
        renderOnlineDesigns()
      }, design.available <= 0 || (!chosen && selections.size >= entry.maxEyeballDesigns), 'eyeball-designs'))
    }
    height()
  }
  async function loadDesigns(initial = false) {
    if (!entry || designsLoading || (busy && !initial) || pendingCommand) return
    if (!initial && selections.size && !await window.qslConfirm({
      message: words('重新读取卡款会清空当前选择，是否继续？', 'Reloading card designs clears the current selection. Continue?'),
      confirmLabel: words('重新读取卡款', 'Reload designs'), cancelLabel: words('取消', 'Cancel'), intent: 'discard'
    })) return
    if (!entry || designsLoading || (busy && !initial) || pendingCommand || done) return
    designsLoading = true
    choiceReadRevision++
    const generation = pageGeneration
    updateControls()
    status('design-status', words('正在读取可选卡款…', 'Loading card designs...'))
    try {
      const result = await request('designs', { callsignId: entry.callsignId, kind })
      if (generation !== pageGeneration) return
      if (!Array.isArray(result?.items)) throw new Error('Invalid designs response')
      designs = result.items
      selections.clear()
      onActualInput()
      if (online) renderOnlineDesigns()
      else renderQsos()
      status('design-status', designs.length ? '' : words('当前没有可申请卡款。', 'No card designs are currently available.'))
    } catch (error) { if (generation === pageGeneration) status('design-status', failure(error), true) }
    finally { if (generation === pageGeneration) { designsLoading = false; updateControls() } }
  }
  function renderQsos() {
    el('qso-rows').replaceChildren()
    el('qso-table').hidden = !qsos.length
    updateControls()
    for (const [index, item] of qsos.entries()) {
      const selected = selections.has(item.ref)
      const row = text('tr', '', item.canApply ? 'qso-row' : 'qso-row disabled')
      const chooseCell = document.createElement('td')
      const checkbox = document.createElement('input')
      checkbox.type = 'checkbox'
      checkbox.className = 'row-check'
      checkbox.checked = selected
      checkbox.disabled = !item.canApply || (!selected && selections.size >= 20)
      checkbox.setAttribute('aria-label', words(`选择本页第 ${index + 1} 条通联`, `Select QSO ${index + 1} on this page`))
      const toggle = () => {
        if (selections.has(item.ref)) selections.delete(item.ref)
        else if (selections.size < 20) selections.set(item.ref, { qsoRef: item.ref, designRef: null, fields: item.fields })
        onActualInput()
        renderQsos()
      }
      checkbox.addEventListener('change', toggle)
      chooseCell.append(checkbox)
      row.append(chooseCell)
      const identityCell = text('td', (qsoPage - 1) * 20 + index + 1)
      identityCell.append(text('div', `${item.fields.stationCallsign || '—'} → ${item.fields.call || '—'}`, 'hint'))
      row.append(identityCell)
      for (const value of [item.fields.qsoDate || '—', item.fields.timeOn || '—']) row.append(text('td', value, 'qso-timestamp'))
      const signalCell = text('td', item.fields.freq || '—')
      signalCell.append(text('div', `${item.fields.band || '—'} · ${item.fields.mode || '—'}`, 'hint'))
      row.append(signalCell, text('td', item.fields.qth || '—'))
      const stateCell = document.createElement('td')
      stateCell.append(text('span', item.canApply ? words('可申请', 'Available') : item.reason || words('暂不可申请', 'Unavailable'), item.canApply ? 'status-text status-available' : 'status-text status-review-pending'))
      row.append(stateCell)
      const action = text('td', '', 'qso-action')
      const button = bilingual(text('button', '', selected ? 'select-qso-button selected' : 'select-qso-button'), selected ? '已选择此记录' : '申请此记录的卡片', selected ? 'Selected' : 'Request Card for This QSO')
      button.type = 'button'
      button.disabled = selected || checkbox.disabled
      button.addEventListener('click', toggle)
      action.append(button)
      row.append(action)
      el('qso-rows').append(row)
      if (selected) {
        const choiceRow = text('tr', '', 'card-version-row')
        const cell = document.createElement('td')
        cell.colSpan = 8
        const panel = text('div', '', 'card-version-panel')
        panel.append(text('p', words(`为第 ${(qsoPage - 1) * 20 + index + 1} 条通联选择卡款`, 'Choose a design for this QSO'), 'card-version-panel-title'))
        const grid = text('div', '', 'card-version-grid')
        for (const design of designs) grid.append(designOption(design, selections.get(item.ref).designRef === design.ref, () => {
          selections.set(item.ref, { qsoRef: item.ref, designRef: design.ref, fields: item.fields, name: design.name })
          onActualInput()
          renderQsos()
        }, design.available <= 0, `qso-design-${index}`))
        panel.append(grid)
        cell.append(panel)
        choiceRow.append(cell)
        el('qso-rows').append(choiceRow)
      }
    }
    el('selection-summary').textContent = selections.size ? words(`已选择 ${selections.size} 条通联（最多20条）；当前页以外的选择仍保留。`, `${selections.size} QSOs selected (maximum 20). Selections on other pages are retained.`) : ''
    updateControls()
    height()
  }
  async function loadQsos(page = 1, fresh = false, order = qsoOrder) {
    if (!entry || busy || qsoLoading || pendingCommand) return
    const targetCall = fresh ? call() : qsoCall
    if (!targetCall) { status('qso-status', words('请填写呼号。', 'Enter your call sign.'), true); return }
    const current = ++qsoRequest
    qsoLoading = true
    updateControls()
    status('qso-status', words('正在查询通联记录…', 'Searching QSO records...'))
    try {
      const result = await request(order === 'ASC' ? 'qsos?order=ASC' : 'qsos', { callsignId: entry.callsignId, call: targetCall, page, size: 20 })
      if (current !== qsoRequest || targetCall !== call()) return
      if (typeof result?.call !== 'string' || !result.call.trim() || !Array.isArray(result.items)
        || result.page !== page || result.size !== 20 || !Number.isSafeInteger(result.total)) throw new Error('Invalid QSO page')
      if (fresh) selections.clear()
      qsoCall = result.call
      el('call').value = qsoCall
      qsoPage = result.page
      qsoOrder = order
      qsoTotal = result.total
      qsos = result.items
      renderQsos()
      el('qso-page').textContent = words(`第 ${qsoPage} 页，共 ${qsoTotal} 条`, `Page ${qsoPage}, ${qsoTotal} records`)
      status('qso-status', qsos.length ? words('通联日期和时间按 UTC 显示。', 'QSO dates and times are in UTC.') : words('未找到匹配的通联记录。', 'No matching QSO records.'))
      onActualInput()
    } catch (error) { if (current === qsoRequest) status('qso-status', failure(error), true) }
    finally { if (current === qsoRequest) { qsoLoading = false; updateControls() } }
  }
  function showRoute() {
    for (const [id, route] of [['direct-fields', 'DIRECT'], ['bureau-fields', 'BUREAU'], ['proposal-fields', 'PROPOSED_BUREAU']]) {
      el(id).hidden = textValue('route') !== route
      el(id).disabled = textValue('route') !== route
    }
    onActualInput()
    height()
  }
  async function loadBureaus(page = 1) {
    if (!entry || busy || bureausLoading || pendingCommand) return
    bureausLoading = true
    choiceReadRevision++
    const generation = pageGeneration
    updateControls()
    status('bureau-status', words('正在查询正式卡片局…', 'Searching QSL bureaus...'))
    try {
      const result = await request('bureaus', { callsignId: entry.callsignId, kind, query: bureauQuery, page, size: 20 })
      if (generation !== pageGeneration) return
      if (!Array.isArray(result?.items) || result.page !== page || result.size !== 20 || !Number.isSafeInteger(result.total)) throw new Error('Invalid bureau page')
      bureauPage = result.page
      bureauTotal = result.total
      el('bureau-options').replaceChildren()
      for (const bureau of result.items) {
        const label = text('label', '', 'request-bureau')
        const radio = document.createElement('input')
        radio.type = 'radio'
        radio.name = 'bureau'
        radio.checked = selectedBureau === bureau.id
        const facts = document.createElement('span')
        facts.append(text('strong', [bureau.name, bureau.country].filter(Boolean).join(' · ')), text('p', [bureau.recipient, bureau.addressLine1, bureau.addressLine2].filter(Boolean).join(' · ')))
        if (bureau.postalCode) facts.append(text('p', words(`邮编：${bureau.postalCode}`, `Postal code: ${bureau.postalCode}`)))
        radio.addEventListener('change', () => {
          selectedBureau = bureau.id
          el('bureau-selected').textContent = words(`当前选择：${bureau.name}`, `Selected: ${bureau.name}`)
          onActualInput()
        })
        label.append(radio, facts)
        el('bureau-options').append(label)
      }
      el('bureau-page').textContent = words(`第 ${bureauPage} 页，共 ${bureauTotal} 条`, `Page ${bureauPage}, ${bureauTotal} bureaus`)
      status('bureau-status', result.items.length ? '' : words('没有符合条件的正式卡片局。', 'No matching QSL bureaus.'))
    } catch (error) { if (generation === pageGeneration) status('bureau-status', failure(error), true) }
    finally { if (generation === pageGeneration) { bureausLoading = false; updateControls(); height() } }
  }
  function delivery() {
    const route = textValue('route')
    if (route === 'DIRECT') return { route, contact: { recipient: textValue('recipient'), country: optional('country'), addressLine1: optional('address-line1'), addressLine2: textValue('address-line2'), postalCode: optional('postal-code'), phone: optional('phone') }, bureauId: null, proposedBureau: null }
    if (route === 'BUREAU') return { route, contact: null, bureauId: selectedBureau, proposedBureau: null }
    return { route, contact: null, bureauId: null, proposedBureau: { name: textValue('proposal-name'), country: textValue('proposal-country'), recipient: textValue('proposal-recipient'), addressLine1: optional('proposal-address-line1'), addressLine2: textValue('proposal-address-line2'), postalCode: optional('proposal-postal-code'), phone: optional('proposal-phone'), email: optional('proposal-email'), instructions: optional('proposal-instructions') } }
  }
  function onlineCallStatus(message, error = false) {
    el('call-status').hidden = !message
    status('call-status', message, error)
  }
  function resetOnlineCall() {
    onlineCallCheck = undefined
    el('call-subject-field').hidden = true
    el('call-subject').disabled = true
    el('call-subject').value = ''
    onlineCallStatus('')
  }
  function checkOnlineCall() {
    const targetCall = call()
    if (!entry || !targetCall) return
    if (onlineCallCheck?.call === targetCall) return onlineCallCheck.result
    const check = { call: targetCall, result: undefined }
    onlineCallCheck = check
    onlineCallStatus('正在核对呼号…')
    check.result = request('online-callsign', { callsignId: entry.callsignId, call: targetCall })
      .then(result => {
        if (onlineCallCheck !== check || call() !== targetCall) return
        if (typeof result?.requiresSubject !== 'boolean') throw new Error('Invalid online callsign check')
        el('call-subject-field').hidden = !result.requiresSubject
        el('call-subject').disabled = !result.requiresSubject
        onlineCallStatus('')
        return result
      }).catch(error => {
        if (onlineCallCheck !== check) return
        onlineCallCheck = undefined
        onlineCallStatus(failure(error), true)
      })
    return check.result
  }
  function application() {
    return {
      kind, call: online ? call() : qsoCall || call(),
      ...(online && !el('call-subject-field').hidden ? { callSubject: optional('call-subject') } : {}),
      selections: Array.from(selections.values(), item => ({ qsoRef: item.qsoRef, designRef: item.designRef })),
      delivery: delivery(), email: textValue('email'), message: optional('message'),
    }
  }
  function fingerprint() { return JSON.stringify(application()) }
  async function verifyEmail(action) {
    if (!entry?.verificationRequired || busy || pendingCommand || !el('email').reportValidity()) return
    onActualInput()
    if (action === 'verify' && !/^[0-9]{6}$/.test(textValue('email-code'))) { status('verification-status', words('请填写6位数字验证码。', 'Enter the six-digit code.'), true); return }
    let current
    try { current = ensureIdentity() } catch { identityFailure(); return }
    busy = true
    if (action === 'send') proof = undefined
    updateControls()
    status('verification-status', action === 'send' ? words('正在申请验证码…', 'Requesting a verification code...') : words('正在验证…', 'Verifying...'))
    try {
      const result = await request(`email/${action}`, { callsignId: entry.callsignId, kind, ...current, ...(action === 'verify' ? { code: textValue('email-code') } : {}) })
      if (typeof result?.expiresAt !== 'string' || (action === 'verify' && typeof result.proof !== 'string')) throw new Error('Invalid verification response')
      if (action === 'send') {
        proof = undefined
        status('verification-status', words(`验证码申请已提交，请检查邮箱。有效期至 ${time(result.expiresAt)}。`, `Code requested. Check your email; expires ${time(result.expiresAt)}.`))
      } else {
        proof = { value: result.proof, expiresAt: result.expiresAt }
        status('verification-status', words(`邮箱已验证；有效期至 ${time(result.expiresAt)}。`, `Email verified; valid until ${time(result.expiresAt)}.`), false, true)
      }
    } catch (error) { status('verification-status', failure(error), true) }
    finally { busy = false; updateControls() }
  }
  function renderSuccess(receipt, command) {
    const states = { PENDING: '待审核 / Pending review', WAITING_CORRECTION: '待补正 / Correction required', APPROVED: '审核通过 / Approved', REJECTED: '已拒绝 / Rejected', COMPLETED: '办理完成 / Completed' }
    if (typeof receipt?.applicationId !== 'string' || !receipt.applicationId || !Object.prototype.hasOwnProperty.call(states, receipt.state)) throw new Error('Invalid receipt')
    const result = el('success')
    result.replaceChildren(text('h2', words('申请已保存', 'Application Saved')))
    result.append(text('p', `${entry.call} ← ${command.application.call}`), text('p', words(`当前状态：${states[receipt.state]}`, `Current status: ${states[receipt.state]}`)), text('p', words(`提交时间：${time(receipt.submittedAt)}`, `Submitted: ${time(receipt.submittedAt)}`)))
    if (receipt.preparationPending || receipt.auditPending) result.append(text('p', words('申请已保存，尚有受理步骤待完成，请稍后查看进度或联系办理人员。', 'The application is saved with processing still pending. Check progress later or contact the station.')))
    const link = text('a', words('打开本次申请的专属进度页', 'Open Your Private Progress Page'))
    link.href = `/apis/api.qsl.halo.run/v1alpha1/application-progress#${encodeURIComponent(receipt.applicationId)}/${command.application.progressToken}`
    link.target = '_blank'
    link.rel = 'noopener noreferrer'
    result.append(link, text('p', words('请保存此专属链接。链接可长期查看进度，请勿公开分享。', 'Save this private link to check progress. Do not share it publicly.')))
    result.append(text('h3', words('向本站寄卡时使用的公开收件资料', 'Public Details for Sending Cards to This Station')))
    for (const [label, receiving] of [
      [words('中文收件资料', 'Receiving Details in Chinese'), entry.receiving],
      [words('英文收件资料', 'Receiving Details in English'), entry.receivingEn],
    ]) {
      result.append(text('h4', label))
      const lines = receiving ? [receiving.recipient, receiving.addressLine1, receiving.addressLine2, receiving.country, receiving.postalCode, receiving.phone, receiving.email].filter(Boolean) : []
      result.append(text('p', lines.length ? lines.join('\n') : words('此组收件资料尚未填写，请联系办理人员。', 'This set of receiving details is not configured. Contact the station.'), 'request-status'))
    }
    result.hidden = false
    el('request-form').hidden = true
    done = true
    pendingCommand = undefined
    status('submit-status', '')
    height()
  }
  async function sendOriginal() {
    if (busy || !pendingCommand) return
    busy = true
    updateControls()
    status('submit-status', words('正在保存并核对申请结果…', 'Saving and checking the application...'))
    try { renderSuccess(await request('submit', pendingCommand), pendingCommand) }
    catch (error) {
      const definitive = [400, 404, 409].includes(error?.status)
      if (definitive) pendingCommand = undefined
      const message = error?.status === 503 && error.code === 'APPLICATION_REVIEW_PENDING'
        ? words('申请已受理，自动审核结果待核对。已保留原申请，请点击“核对原申请结果”或联系办理人员，不要另填一份重复申请。', 'Your application has been accepted, but the automatic review result needs checking. Use “Check Original Submission” or contact the station. Do not create another application.')
        : error?.status === 429 && error.code === 'APPLICATION_COOLDOWN'
        ? words(
          `${error.message}${error.retryAt ? ` 可再次申请时间：${time(error.retryAt)}。` : ''} 原申请内容已保留，请在允许时间后点击“核对原申请结果”。`,
          `This callsign is still within the application cooldown.${error.retryAt ? ` Next application time: ${time(error.retryAt)}.` : ''} Your original submission is preserved. Select “Check Original Submission” after that time.`,
        )
        : error?.status === 429
        ? words('操作过于频繁，已保留原申请。请稍后点击“核对原申请结果”，以免重复提交。', 'Too many attempts. Your submission is saved for this check. Please wait before selecting “Check Original Submission” to avoid a duplicate.')
        : definitive ? error.message : words('提交结果暂未确认，已锁定原申请内容。请点击“核对原申请结果”，不要另填一份重复申请。', 'The result is not yet confirmed. The original submission is preserved. Use “Check Original Submission” rather than creating a duplicate.')
      status('submit-status', message, true)
    } finally { busy = false; updateControls() }
  }
  async function submit(event) {
    event.preventDefault()
    if (!entry || busy || pendingCommand || done || designsLoading || qsoLoading || bureausLoading || !el('request-form').reportValidity()) return
    if (online) {
      const targetCall = call()
      const selectionRevision = choiceReadRevision
      const check = await checkOnlineCall()
      if (!check || targetCall !== call() || !entry || busy || pendingCommand || done) return
      if (selectionRevision !== choiceReadRevision || designsLoading || bureausLoading) {
        status('submit-status', '卡款或卡片局正在读取或已重新读取，请核对当前选择后重新提交。', true)
        return
      }
      if (check.requiresSubject && !textValue('call-subject')) {
        onlineCallStatus('请填写执照呼号。', true)
        el('call-subject').reportValidity()
        return
      }
      onlineCallStatus('')
      if (!el('request-form').reportValidity()) return
    }
    onActualInput()
    if (!selections.size || Array.from(selections.values()).some(item => !item.designRef)) { status('submit-status', words('请选择卡款，并为每条已选通联指定卡款。', 'Select card designs for all chosen QSO records.'), true); return }
    if (!online && qsoCall !== call()) { status('submit-status', words('呼号已修改，请重新查询通联。', 'The call sign changed. Search QSO records again.'), true); return }
    if (textValue('route') === 'BUREAU' && !selectedBureau) { status('submit-status', words('请选择正式卡片局。', 'Select a QSL bureau.'), true); return }
    if (entry.verificationRequired && !proof) { status('submit-status', words('请先验证通知邮箱。', 'Verify your notification email first.'), true); return }
    let current
    try { current = ensureIdentity() } catch { identityFailure(); return }
    const input = application()
    submittedFingerprint = JSON.stringify(input)
    pendingCommand = { callsignId: entry.callsignId, application: { ...input, requestId: current.requestId, progressToken: current.progressToken }, verificationProof: proof?.value || null }
    await sendOriginal()
  }
  const prefillCall = params.get('callSign')?.trim() || params.get('cs')?.trim() || ''
  if (prefillCall.length <= 64) el('call').value = prefillCall
  el('message').value = (online ? params.get('remarks') || params.get('r') || '' : '').slice(0, 2000)
  el('request-form').addEventListener('input', (event) => { if (event.target !== el('email-code') && event.target !== el('bureau-query')) onActualInput() })
  el('request-form').addEventListener('change', (event) => { if (event.target !== el('email-code') && event.target !== el('bureau-query')) onActualInput() })
  el('request-form').addEventListener('submit', submit)
  el('verify-submission').addEventListener('click', sendOriginal)
  el('reload-entry').addEventListener('click', loadEntry)
  el('reload-designs').addEventListener('click', () => void loadDesigns())
  el('send-code').addEventListener('click', () => void verifyEmail('send'))
  el('verify-code').addEventListener('click', () => void verifyEmail('verify'))
  el('route').addEventListener('change', showRoute)
  el('bureau-search').addEventListener('click', () => { bureauQuery = textValue('bureau-query'); void loadBureaus() })
  el('bureau-query').addEventListener('keydown', (event) => { if (event.key === 'Enter') { event.preventDefault(); bureauQuery = textValue('bureau-query'); void loadBureaus() } })
  el('bureau-previous').addEventListener('click', () => void loadBureaus(bureauPage - 1))
  el('bureau-next').addEventListener('click', () => void loadBureaus(bureauPage + 1))
  if (online) {
    el('call').addEventListener('input', () => {
      if (onlineCallCheck?.call !== call()) resetOnlineCall()
    })
    el('call').addEventListener('change', () => { if (!busy && !pendingCommand && !done) void checkOnlineCall() })
    el('call-subject').addEventListener('input', () => {
      if (textValue('call-subject')) onlineCallStatus('')
    })
  } else {
    el('qso-search').addEventListener('click', () => void loadQsos(1, true))
    el('call').addEventListener('keydown', (event) => { if (event.key === 'Enter') { event.preventDefault(); void loadQsos(1, true) } })
    el('call').addEventListener('input', () => {
      if (call() === qsoCall) return
      qsoRequest++
      qsoLoading = false
      qsoCall = ''
      selections.clear()
      qsos = []
      qsoTotal = 0
      qsoPage = 1
      renderQsos()
      el('qso-page').textContent = ''
      status('qso-status', words('呼号已修改，请重新查询。', 'Call sign changed. Search again.'))
      onActualInput()
    })
    el('qso-select-page').addEventListener('change', () => {
      if (qsoLoading || busy || pendingCommand || done) { updateControls(); return }
      const available = qsos.filter(item => item.canApply)
      if (available.every(item => selections.has(item.ref))) {
        for (const item of available) selections.delete(item.ref)
      } else {
        const additions = available.filter(item => !selections.has(item.ref))
        if (selections.size + additions.length > 20) {
          status('qso-status', words('最多选择 20 条，请先减少已选记录。', 'Select at most 20 QSOs. Deselect some QSOs first.'), true)
          updateControls()
          return
        }
        for (const item of additions) selections.set(item.ref, { qsoRef: item.ref, designRef: null, fields: item.fields })
      }
      onActualInput()
      renderQsos()
    })
    el('qso-sort-date').addEventListener('click', () => void loadQsos(1, false, qsoOrder === 'ASC' ? 'DESC' : 'ASC'))
    el('qso-previous').addEventListener('click', () => void loadQsos(qsoPage - 1))
    el('qso-next').addEventListener('click', () => void loadQsos(qsoPage + 1))
  }
  window.addEventListener('beforeunload', (event) => {
    if (done || (!pendingCommand && !busy && (!entry || fingerprint() === baseline))) return
    event.preventDefault()
    event.returnValue = ''
  })
  if (embed) {
    document.body.classList.add('qsl-embed')
    el('page').classList.add('embed')
    if (typeof ResizeObserver !== 'undefined') new ResizeObserver(height).observe(document.body)
    window.addEventListener('resize', height)
  }
  showRoute()
  updateControls()
  void loadEntry()
})()
