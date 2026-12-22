// 数据由插件提供。只按需请求固定文件，检索词不离开浏览器。
const base = '/plugins/qsl-management-v3/assets/postal/'
const limit = 10
const aliases = {
  CN: ['中国大陆', '中国内地', '中华人民共和国', 'PRC'],
  GB: ['UK'], US: ['美利坚合众国'], HK: ['香港', 'Hong Kong'], MO: ['澳门', 'Macau', 'Macao'],
  TW: ['台湾', '中国台湾', 'Taiwan'],
}

function dataset(file, prepare) {
  let pending
  return () => {
    if (!pending) {
      pending = fetch(base + file, { credentials: 'omit', cache: 'no-cache', referrerPolicy: 'no-referrer' })
        .then(response => {
          if (!response.ok) throw new Error('地名数据加载失败')
          return response.json()
        })
        .then(prepare)
        .catch(error => {
          pending = undefined
          throw error
        })
    }
    return pending
  }
}

function key(text) {
  return text.normalize('NFD').replace(/[\u0300-\u036f]/g, '').toLowerCase()
    .replace(/[\s.,，、'’_-]/g, '')
}

const countries = dataset('countries.json', rows => {
  const zh = new Intl.DisplayNames('zh', { type: 'region' })
  const en = new Intl.DisplayNames('en', { type: 'region' })
  return rows.map(([code, iso3]) => {
    const names = [zh.of(code), en.of(code)]
    const keys = [...names, code, iso3, ...(aliases[code] || [])].map(key)
    return { code, names, keys, label: [...names, code, iso3].join(' · ') }
  })
})
const regions = dataset('regions.json', data => {
  if (!Array.isArray(data.CN) || !Array.isArray(data.US)) throw new Error('地名数据格式错误')
  return data
})

// 先列出完全匹配、前缀匹配，再取包含检索词的名称。同类保留数据中的顺序。
function matches(items, query, display) {
  const exact = [], prefix = [], partial = []
  for (const item of items) {
    if (item.keys.includes(query)) exact.push(item)
    else if (prefix.length < limit && item.keys.some(name => name.startsWith(query))) prefix.push(item)
    else if (partial.length < limit && item.keys.some(name => name.includes(query))) partial.push(item)
  }
  return [...exact, ...prefix, ...partial].slice(0, limit).map(display)
}

export async function countrySuggestions(query, english = false) {
  const search = key(query)
  if (!search) return []
  return matches(await countries(), search, item => ({
    value: item.names[english ? 1 : 0], label: item.label,
  }))
}

const indexes = new Map()
function entries(country, data) {
  if (!indexes.has(country.code)) {
    const rows = data[country.code] || []
    indexes.set(country.code, rows.map(row => {
      const [local, en = local] = row
      const keys = row.flatMap(name => [key(name), key(name.split(', ').at(-1))])
      return { local, en, keys, country }
    }))
  }
  return indexes.get(country.code)
}

export async function regionSuggestions(country, query, english = false) {
  const search = key(query)
  const list = await countries()
  const code = key(country)
  const selected = code && list.find(item => item.keys.includes(code))
  if (!search && !selected) return []
  const data = await regions()
  const candidates = selected ? entries(selected, data) : list.flatMap(item => entries(item, data))
  return matches(candidates, search, item => {
    const value = english ? item.en : item.local
    const other = english ? item.local : item.en
    const names = [value]
    if (other !== value) names.push(other)
    if (!selected) names.push(item.country.names[english ? 1 : 0])
    return { value, label: names.join(' · ') }
  })
}

// Vue 表单和公开申请页共用同一个可编辑组合框。只有明确选中时才写入当前字段。
export function bindPostalSuggestions(countryInput, regionInput, english = false) {
  const controller = new AbortController()
  const options = { signal: controller.signal }
  function bind(input, lookup) {
    const popup = document.createElement('span')
    popup.id = input.id + '-postal-options'
    popup.className = 'qsl-postal-options'
    popup.hidden = true
    input.closest('.qsl-postal-field').append(popup)
    input.setAttribute('autocomplete', 'off')
    input.setAttribute('role', 'combobox')
    input.setAttribute('aria-autocomplete', 'list')
    input.setAttribute('aria-controls', popup.id)
    input.setAttribute('aria-expanded', 'false')
    let revision = 0
    let rows = []
    let active = -1

    function close() {
      revision++
      rows = []
      active = -1
      popup.hidden = true
      input.setAttribute('aria-expanded', 'false')
      input.removeAttribute('aria-activedescendant')
    }
    function select(row) {
      input.value = row.value
      input.dispatchEvent(new Event('input', { bubbles: true }))
      close()
    }
    async function update(event) {
      close()
      if (event.isComposing || input.disabled) return
      const current = revision
      const term = input.value
      const country = countryInput.value
      let result
      try {
        result = await lookup(term)
      } catch {
        if (current !== revision) return
        popup.setAttribute('role', 'status')
        popup.textContent = '暂时无法加载地名候选，请手动填写。'
          + (document.body.dataset.kind === 'QSL' ? ' Suggestions unavailable. Enter the address manually.' : '')
        popup.hidden = false
        return
      }
      if (current !== revision || term !== input.value || country !== countryInput.value || !result.length) return
      rows = result
      popup.setAttribute('role', 'listbox')
      popup.replaceChildren(...rows.map((row, index) => {
        const option = document.createElement('span')
        option.id = popup.id + '-' + index
        option.setAttribute('role', 'option')
        option.setAttribute('aria-selected', 'false')
        option.textContent = row.label
        option.addEventListener('mousedown', event => event.preventDefault())
        option.addEventListener('click', event => {
          event.preventDefault()
          select(row)
        })
        return option
      }))
      popup.hidden = false
      input.setAttribute('aria-expanded', 'true')
    }
    input.addEventListener('focus', update, options)
    input.addEventListener('input', update, options)
    input.addEventListener('compositionend', update, options)
    input.addEventListener('blur', close, options)
    input.addEventListener('keydown', event => {
      if (event.isComposing || popup.hidden) return
      if (event.key === 'Escape') {
        event.preventDefault()
        event.stopPropagation()
        close()
      } else if (event.key === 'Enter' && active >= 0) {
        event.preventDefault()
        select(rows[active])
      } else if (rows.length && (event.key === 'ArrowDown' || event.key === 'ArrowUp')) {
        event.preventDefault()
        if (active >= 0) popup.children[active].setAttribute('aria-selected', 'false')
        active = event.key === 'ArrowDown' ? (active + 1) % rows.length : (active <= 0 ? rows.length : active) - 1
        const option = popup.children[active]
        option.setAttribute('aria-selected', 'true')
        input.setAttribute('aria-activedescendant', option.id)
        option.scrollIntoView({ block: 'nearest' })
      }
    }, options)
    return () => {
      close()
      popup.remove()
    }
  }

  const clearCountry = bind(countryInput, value => countrySuggestions(value, english))
  const clearRegion = bind(regionInput, value => regionSuggestions(countryInput.value, value, english))
  return () => {
    controller.abort()
    clearCountry()
    clearRegion()
  }
}
