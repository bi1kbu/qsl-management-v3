(() => {
  'use strict'
  if (window.__qslApplicationEmbedBound) return
  window.__qslApplicationEmbedBound = true
  window.addEventListener('message', (event) => {
    const data = event.data
    if (!data || data.type !== 'qsl-card-height' || typeof data.embedId !== 'string'
      || !Number.isFinite(data.height) || data.height < 0) return
    for (const iframe of document.querySelectorAll('iframe[data-qsl-embed-id]')) {
      if (iframe.dataset.qslEmbedId !== data.embedId || event.source !== iframe.contentWindow) continue
      if (event.origin !== new URL(iframe.src, window.location.href).origin) return
      iframe.style.height = `${Math.max(300, Math.min(100000, Math.ceil(data.height)))}px`
      return
    }
  })
})()
