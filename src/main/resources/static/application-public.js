(() => {
  'use strict'
  const element = (id) => document.getElementById(id)
  const correctionPage = document.body.dataset.page === 'correction'
  const base = '/apis/api.qsl.halo.run/v1alpha1'
  const applicationStates = { PENDING: '待审核', WAITING_CORRECTION: '待补正', APPROVED: '审核通过，待办理', REJECTED: '已拒绝', COMPLETED: '申请办理完成' }
  const kinds = { QSL: 'QSL 卡申请', EYEBALL: '眼球卡申请' }
  const itemStates = { RESERVED: '待办理', CREATED: '已创建卡片', ENDED: '已结束办理', CANCELLED: '申请已拒绝，本项不再办理' }
  const stages = { CREATION: '待制卡', MADE: '已制卡' }
  const deliveries = { UNPACKED: '待装包', AWAITING_DISPATCH: '待寄出', DISPATCHED: '已寄出', RECEIVED: '已确认收件', OPERATION_PENDING: '寄送操作待完成', WAITING_RESEND: '待重新寄送', VOIDED: '已作废', OFFLINE_PENDING: '待当面交付', OFFLINE_UNKNOWN: '当面交付状态待核对', HANDED_OVER: '已当面交付' }
  const access = readAccess()
  let busy = false
  let currentCorrection
  let originalForm = ''
  let pendingSubmission
  let selectedBureau = ''
  let originalBureau = ''
  let bureauName = ''
  let bureauBusy = false
  let bureauPage = 1
  let bureauTotal = 0
  let bureauQuery = ''
  let bureauRequest = 0

  function readAccess() {
    try {
      const parts = window.location.hash.slice(1).split('/').map(decodeURIComponent)
      const expected = correctionPage ? 3 : 2
      if (parts.length !== expected || !parts.every(Boolean)
        || parts[0].length > 128 || !/^[A-Za-z0-9_-]{43}$/.test(parts[expected - 1])
        || (correctionPage && parts[1].length > 128)) return undefined
      return correctionPage ? { applicationId: parts[0], correctionId: parts[1], token: parts[2] }
        : { applicationId: parts[0], token: parts[1] }
    } catch { return undefined }
  }
  function text(tag, value, className) {
    const node = document.createElement(tag)
    node.textContent = value
    if (className) node.className = className
    return node
  }
  function time(value) {
    const date = new Date(value)
    if (typeof value !== 'string' || !value.endsWith('Z') || !Number.isFinite(date.getTime())) return '时间资料无效，请重新读取核对'
    return new Intl.DateTimeFormat('zh-CN', { timeZone: 'UTC', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' }).format(date) + ' UTC'
  }
  function notice(title, value, danger = false) {
    const node = text('section', '', danger ? 'notice danger' : 'notice')
    node.append(text('h3', title), text('p', value, 'preserve'))
    return node
  }
  function describe(list, title, value) { list.append(text('dt', title), text('dd', value)) }
  function renderProgress(value) {
    if (!value || !Array.isArray(value.choices) || !Array.isArray(value.cards)
      || !Object.prototype.hasOwnProperty.call(applicationStates, value.state)) throw new Error('无法读取完整申请进度，请重新核对。')
    const container = element('progress')
    container.replaceChildren()
    const overview = text('section', '', 'panel')
    overview.append(text('h2', applicationStates[value.state]))
    const facts = document.createElement('dl')
    describe(facts, '我方呼号', value.stationCallsign)
    describe(facts, '申请人呼号', value.call)
    describe(facts, '申请类型', kinds[value.kind] || '类型待核对')
    describe(facts, '提交时间', time(value.submittedAt))
    if (value.reviewedAt) describe(facts, '最近审核', time(value.reviewedAt))
    overview.append(facts)
    if (value.processing) overview.append(text('p', '当前还有办理记录待完成，请稍后重新读取进度。', 'hint'))
    if (value.rejectionReason) overview.append(notice('拒绝原因', value.rejectionReason, true))
    if (value.state === 'WAITING_CORRECTION') {
      if (value.correctionInstructions) overview.append(notice('补正要求', value.correctionInstructions))
      if (value.correctionDeadline) overview.append(text('p', `补正截止：${time(value.correctionDeadline)}`))
      overview.append(text('p', '请打开审核人员提供的补正链接提交资料。', 'hint'))
    }
    container.append(overview)
    const choices = text('section', '', 'panel')
    choices.append(text('h2', '申请时选择的卡款'))
    for (const choice of value.choices) {
      const card = text('section', '', 'card')
      card.append(text('h3', choice.name))
      if (choice.designVersion) card.append(text('p', `卡款版本：${choice.designVersion}`))
      card.append(text('p', value.kind === 'QSL' ? `${choice.qsoCount} 条通联` : `${choice.eyeballCardCount} 张眼球卡`))
      choices.append(card)
    }
    container.append(choices)
    const results = text('section', '', 'panel')
    results.append(text('h2', '逐卡办理与寄送进度'))
    if (!value.cards.length) results.append(text('p', '尚无逐卡办理记录。', 'hint'))
    for (const item of value.cards) {
      const card = text('section', '', 'card')
      card.append(text('h3', `第 ${item.number} 项 · ${item.designName}`))
      if (item.designVersion) card.append(text('p', `卡款版本：${item.designVersion}`))
      if (item.qsoCount) card.append(text('p', `${item.qsoCount} 条通联`))
      card.append(text('p', itemStates[item.state] || '办理状态待核对'))
      if (item.stage) card.append(text('p', stages[item.stage] || '制卡状态待核对'))
      if (item.delivery) card.append(text('p', deliveries[item.delivery] || '寄送状态待核对'))
      if (item.endReason) card.append(text('p', `结束原因：${item.endReason}`, 'preserve'))
      results.append(card)
    }
    container.append(results)
    container.hidden = false
  }
  async function request(path, body) {
    const response = await fetch(`${base}/${path}`, {
      method: 'POST', credentials: 'omit', cache: 'no-store', referrerPolicy: 'no-referrer',
      headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
    })
    if (!response.ok) {
      let message = response.status === 404 ? '此专属链接不可用，请核对完整链接。' : '暂时无法完成，请稍后重新核对结果。'
      if (response.status === 400 || response.status === 409) {
        const data = await response.json().catch(() => undefined)
        if (typeof data?.message === 'string') message = data.message
      }
      const failure = new Error(message)
      failure.status = response.status
      throw failure
    }
    return response.json()
  }
  function setBusy(value) {
    busy = value
    element('reload').disabled = value
    if (!correctionPage) return
    element('fields').disabled = value || !!pendingSubmission
    element('submit').disabled = value || !!pendingSubmission
    element('verify-submission').disabled = value
  }
  function failRead(error) {
    element('message').textContent = error instanceof Error && error.status ? error.message : '暂时无法读取，请稍后重试。'
    element('message').className = 'error'
    element('reload').hidden = error?.status === 404
    element('progress').hidden = true
    if (correctionPage) element('correction').hidden = true
  }
  async function load() {
    if (busy || pendingSubmission) return
    if (!access) {
      element('message').textContent = '此专属链接不完整或无效，请使用收到的完整链接。'
      element('message').className = 'error'
      return
    }
    if (correctionPage && isDirty() && !await window.qslConfirm({
      message: '重新读取将放弃尚未提交的补正输入，是否继续？',
      confirmLabel: '重新读取', cancelLabel: '取消', intent: 'discard'
    })) return
    if (busy || pendingSubmission) return
    setBusy(true)
    element('message').className = ''
    element('message').textContent = '正在读取…'
    try {
      if (correctionPage) showCorrection(await request('application-correction/view', access))
      else renderProgress(await request('application-progress/view', access))
      element('message').textContent = ''
      element('reload').hidden = false
    } catch (error) { failRead(error) } finally { setBusy(false) }
  }
  function showCorrection(value) {
    if (!value?.delivery || !['DIRECT', 'BUREAU', 'PROPOSED_BUREAU'].includes(value.delivery.route)) throw new Error('补正资料无效')
    currentCorrection = value
    element('identity').textContent = `${value.stationCallsign} ← ${value.call} · ${kinds[value.kind] || '申请补正'}`
    element('instructions').textContent = value.instructions
    element('deadline').textContent = time(value.deadline)
    element('email').textContent = value.email || '首次申请未填写'
    element('route').value = value.delivery.route
    const contact = value.delivery.contact || {}
    for (const [id, key] of [['recipient', 'recipient'], ['country', 'country'], ['address-line1', 'addressLine1'], ['address-line2', 'addressLine2'], ['postal-code', 'postalCode'], ['phone', 'phone']]) element(id).value = contact[key] || ''
    const proposal = value.delivery.proposedBureau || {}
    for (const [id, key] of [['name', 'name'], ['country', 'country'], ['recipient', 'recipient'], ['address-line1', 'addressLine1'], ['address-line2', 'addressLine2'], ['postal-code', 'postalCode'], ['phone', 'phone'], ['email', 'email'], ['instructions', 'instructions']]) element(`proposal-${id}`).value = proposal[key] || ''
    selectedBureau = value.delivery.bureauId || ''
    originalBureau = selectedBureau
    bureauName = ''
    bureauRequest++
    bureauBusy = false
    bureauPage = 1
    bureauTotal = 0
    bureauQuery = ''
    element('bureau-query').value = ''
    element('bureau-options').replaceChildren()
    element('bureau-message').textContent = ''
    element('bureau-page').textContent = ''
    element('explanation').value = ''
    element('submit-message').textContent = ''
    element('verify-submission').hidden = true
    element('correction').hidden = false
    element('progress').hidden = true
    showRoute()
    originalForm = formSnapshot()
  }
  function showRoute() {
    const route = element('route').value
    for (const [id, choice] of [['direct-fields', 'DIRECT'], ['bureau-fields', 'BUREAU'], ['proposal-fields', 'PROPOSED_BUREAU']]) {
      element(id).hidden = route !== choice
      element(id).disabled = route !== choice
    }
    showBureauSelection()
    updateBureauControls()
  }
  function showBureauSelection() {
    element('bureau-current').textContent = selectedBureau ? bureauName ? `当前选择：${bureauName}` : '当前保留本轮原选正式卡片局；可查询名录后改选。' : '请从正式名录中选择卡片局。'
    element('bureau-keep').hidden = !originalBureau || selectedBureau === originalBureau
  }
  function updateBureauControls() {
    element('bureau-search').disabled = bureauBusy
    element('bureau-previous').disabled = bureauBusy || bureauPage <= 1
    element('bureau-next').disabled = bureauBusy || bureauPage * 20 >= bureauTotal
  }
  async function loadBureaus(page) {
    if (busy || bureauBusy || !currentCorrection || pendingSubmission) return
    const current = ++bureauRequest
    bureauBusy = true
    updateBureauControls()
    element('bureau-message').textContent = '正在查询正式卡片局…'
    element('bureau-message').className = ''
    try {
      const result = await request('application-correction/bureaus', { access, page, size: 20, query: bureauQuery })
      if (current !== bureauRequest) return
      if (!Array.isArray(result?.items) || result.page !== page || result.size !== 20 || !Number.isSafeInteger(result.total)) throw new Error('卡片局列表无效')
      bureauPage = result.page
      bureauTotal = result.total
      element('bureau-options').replaceChildren()
      for (const bureau of result.items) {
        const label = text('label', '', 'bureau-choice')
        const radio = document.createElement('input')
        radio.type = 'radio'
        radio.name = 'bureau-choice'
        radio.value = bureau.id
        radio.checked = bureau.id === selectedBureau
        const facts = document.createElement('div')
        facts.append(text('strong', [bureau.name, bureau.country].filter(Boolean).join(' · ')), text('p', [bureau.recipient, bureau.addressLine1, bureau.addressLine2].filter(Boolean).join(' · '), 'preserve'))
        if (bureau.postalCode) facts.append(text('p', `邮编：${bureau.postalCode}`))
        radio.addEventListener('change', () => {
          if (busy || pendingSubmission) return
          selectedBureau = bureau.id
          bureauName = bureau.name
          showBureauSelection()
        })
        label.append(radio, facts)
        element('bureau-options').append(label)
        if (radio.checked) { bureauName = bureau.name; showBureauSelection() }
      }
      element('bureau-message').textContent = result.items.length ? '' : '没有符合条件的正式卡片局，请调整名称或国家／地区。'
      element('bureau-page').textContent = `第 ${result.page} 页，共 ${result.total} 条`
    } catch (error) {
      if (current !== bureauRequest) return
      element('bureau-message').textContent = error?.status ? error.message : '暂时无法查询正式卡片局，请稍后重试。'
      element('bureau-message').className = 'error'
    } finally {
      if (current === bureauRequest) { bureauBusy = false; updateBureauControls() }
    }
  }
  const value = (id) => element(id).value.trim()
  const optional = (id) => value(id) || null
  function delivery() {
    const route = value('route')
    if (route === 'DIRECT') return { route, contact: { recipient: value('recipient'), country: optional('country'), addressLine1: optional('address-line1'), addressLine2: value('address-line2'), postalCode: optional('postal-code'), phone: optional('phone') }, bureauId: null, proposedBureau: null }
    if (route === 'BUREAU') return { route, contact: null, bureauId: selectedBureau, proposedBureau: null }
    return { route, contact: null, bureauId: null, proposedBureau: { name: value('proposal-name'), country: value('proposal-country'), recipient: value('proposal-recipient'), addressLine1: optional('proposal-address-line1'), addressLine2: value('proposal-address-line2'), postalCode: optional('proposal-postal-code'), phone: optional('proposal-phone'), email: optional('proposal-email'), instructions: optional('proposal-instructions') } }
  }
  function formSnapshot() { return JSON.stringify({ delivery: delivery(), explanation: value('explanation') }) }
  function isDirty() { return !!currentCorrection && formSnapshot() !== originalForm }
  async function sendSubmission() {
    if (busy || !pendingSubmission) return
    setBusy(true)
    element('submit-message').className = ''
    element('submit-message').textContent = '正在提交并核对补正结果…'
    try {
      const result = await request('application-correction/submit', pendingSubmission)
      renderProgress(result)
      pendingSubmission = undefined
      currentCorrection = undefined
      element('correction').hidden = true
      element('reload').hidden = true
      element('message').className = 'success'
      element('message').textContent = '本轮补正已保存。以下为当前申请进度；今后请使用原长期进度链接查看。'
    } catch (error) {
      const definitive = [400, 404, 409].includes(error?.status)
      if (definitive) pendingSubmission = undefined
      element('submit-message').className = 'error'
      element('submit-message').textContent = definitive ? error.message : '本次提交结果暂未确认，已保留原提交内容。请点击“核对本次提交结果”，不要另填一份补正。'
      element('verify-submission').hidden = definitive
      element('reload').hidden = !definitive
    } finally { setBusy(false) }
  }
  if (correctionPage) {
    element('route').addEventListener('change', showRoute)
    element('bureau-search').addEventListener('click', () => { bureauQuery = value('bureau-query'); void loadBureaus(1) })
    element('bureau-query').addEventListener('keydown', (event) => {
      if (event.key !== 'Enter') return
      event.preventDefault()
      bureauQuery = value('bureau-query')
      void loadBureaus(1)
    })
    element('bureau-previous').addEventListener('click', () => void loadBureaus(bureauPage - 1))
    element('bureau-next').addEventListener('click', () => void loadBureaus(bureauPage + 1))
    element('bureau-keep').addEventListener('click', () => {
      selectedBureau = originalBureau
      bureauName = ''
      for (const radio of element('bureau-options').querySelectorAll('input')) radio.checked = radio.value === selectedBureau
      showBureauSelection()
    })
    element('correction-form').addEventListener('submit', async (event) => {
      event.preventDefault()
      if (busy || pendingSubmission || !currentCorrection || !element('correction-form').reportValidity()) return
      if (value('route') === 'BUREAU' && !selectedBureau) {
        element('submit-message').className = 'error'
        element('submit-message').textContent = '请先选择正式卡片局。'
        return
      }
      if (!await window.qslConfirm({
        message: '请确认本次寄送资料和补充说明。保存后，本轮补正将结束并重新等待审核。',
        confirmLabel: '确认提交补正', cancelLabel: '取消', intent: 'submit'
      })) return
      if (busy || pendingSubmission || !currentCorrection) return
      try {
        pendingSubmission = { access, content: { requestId: crypto.randomUUID(), delivery: delivery(), explanation: optional('explanation') } }
      } catch {
        element('submit-message').className = 'error'
        element('submit-message').textContent = '当前浏览器无法安全提交，请使用 HTTPS 链接重试或联系办理人员。'
        return
      }
      void sendSubmission()
    })
    element('verify-submission').addEventListener('click', () => void sendSubmission())
    window.addEventListener('beforeunload', (event) => {
      if (!busy && !pendingSubmission && !isDirty()) return
      event.preventDefault()
      event.returnValue = ''
    })
  }
  element('reload').addEventListener('click', load)
  window.addEventListener('hashchange', () => window.location.reload())
  void load()
})()
