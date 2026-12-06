(() => {
  'use strict'
  if (window.parent === window) return

  const params = new URLSearchParams(window.location.search)
  if (!['1', 'true', 'yes'].includes((params.get('embed') || '').toLowerCase())) return

  const rawEmbedId = params.get('embedId') || params.get('eid') || ''
  const embedId = /^[A-Za-z0-9_-]{1,64}$/.test(rawEmbedId) ? rawEmbedId : 'qsl-exchange-default'
  const sendHeight = () => window.parent.postMessage({
    type: 'qsl-card-height', embedId,
    height: Math.max(document.body.scrollHeight, document.documentElement.scrollHeight),
  }, '*')

  window.addEventListener('resize', sendHeight)
  sendHeight()
})()
