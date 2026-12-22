import { readFileSync } from 'node:fs'
import { afterEach, expect, it, vi } from 'vitest'

const base = '/plugins/qsl-management-v3/assets/postal/'
const load = () => import('../../src/main/resources/static/postal-suggestions.js')
const serve = async (url: string) => {
  if (!url.startsWith(base)) throw new Error('unexpected request')
  const file = new URL(
    '../../src/main/resources/static/postal/' + url.slice(base.length),
    import.meta.url,
  )
  return new Response(readFileSync(file, 'utf8'))
}

afterEach(() => {
  vi.unstubAllGlobals()
  vi.resetModules()
})

it('用国家中英文和代码查同一份离线资料，只向本站请求固定资源', async () => {
  const fetch = vi.fn(serve)
  vi.stubGlobal('fetch', fetch)
  const { countrySuggestions, regionSuggestions } = await load()
  for (const name of ['中国', 'China', 'cn', 'CHN']) {
    expect((await countrySuggestions(name))[0].value).toBe('中国')
    expect((await countrySuggestions(name, true))[0].value).toBe('China')
  }
  expect((await countrySuggestions('USA'))[0].value).toBe('美国')
  expect(fetch).toHaveBeenCalledTimes(1)
  expect((await regionSuggestions('美国', 'San Francisco'))[0].value).toBe(
    'California, San Francisco',
  )
  expect(await regionSuggestions('CN', 'San Francisco')).toEqual([])
  expect((await regionSuggestions('CHN', 'Guangzhou'))[0].value).toBe('广东省广州市')
  expect((await regionSuggestions('中国', '广州', true))[0].value).toBe('Guangdong, Guangzhou')
  expect((await regionSuggestions('CN', 'Beijing'))[0].value).toBe('北京市')
  expect(await regionSuggestions('中国', '海淀区')).toEqual([])
  expect((await regionSuggestions('BR', 'Sao Paulo'))[0].value).toBe('São Paulo')
  expect(
    (await regionSuggestions('', 'Toronto')).some((item) => item.label.includes('加拿大')),
  ).toBe(true)
  expect(fetch.mock.calls.map(([url]) => url)).toEqual([
    base + 'countries.json',
    base + 'regions.json',
  ])
})

class Field extends EventTarget {
  id = 'address'
  value = ''
  hidden = false
  textContent = ''
  children: Field[] = []
  attrs = new Map<string, string>()
  closest() {
    return this
  }
  append(child: Field) {
    this.children.push(child)
  }
  replaceChildren(...children: Field[]) {
    this.children = children
  }
  setAttribute(key: string, value: string) {
    this.attrs.set(key, value)
  }
  removeAttribute(key: string) {
    this.attrs.delete(key)
  }
  scrollIntoView() {}
  remove() {}
  type(text: string) {
    this.value = text
    this.dispatchEvent(new Event('input'))
  }
  press(key: string) {
    this.dispatchEvent(Object.assign(new Event('keydown'), { key }))
  }
}

const flush = () => new Promise((resolve) => setImmediate(resolve))
async function form() {
  vi.stubGlobal('document', { createElement: () => new Field(), body: { dataset: {} } })
  const country = new Field()
  const region = new Field()
  const { bindPostalSuggestions } = await load()
  const stop = bindPostalSuggestions(
    country as unknown as HTMLInputElement,
    region as unknown as HTMLInputElement,
  )
  return { country, region, stop, countries: country.children[0], regions: region.children[0] }
}

it('键盘和鼠标均需明确选择，补写区县、换国家与解绑不改其他栏', async () => {
  vi.stubGlobal('fetch', serve)
  const { country, region, stop, countries, regions } = await form()
  country.type('cn')
  await flush()
  expect(countries.children[0].textContent).toContain('CHN')
  country.press('ArrowDown')
  country.press('Enter')
  expect(country.value).toBe('中国')
  expect(countries.hidden).toBe(true)
  region.type('北京')
  await flush()
  regions.children[0].dispatchEvent(new Event('click'))
  expect(region.value).toBe('北京市')
  region.type(region.value + '海淀区')
  country.type('US')
  await flush()
  country.press('Escape')
  expect(countries.hidden).toBe(true)
  expect(region.value).toBe('北京市海淀区')
  stop()
  country.type('FR')
  await flush()
  expect(countries.hidden).toBe(true)
})

it('加载失败仍可手填，重试时只展示最新检索并丢弃失焦结果', async () => {
  const fetch = vi.fn(serve).mockResolvedValueOnce(new Response('', { status: 503 }))
  vi.stubGlobal('fetch', fetch)
  const { country, countries } = await form()
  country.type('CN')
  await flush()
  expect(country.value).toBe('CN')
  expect(countries.textContent).toContain('手动填写')
  country.type('US')
  country.type('CN')
  await flush()
  expect(countries.children[0].textContent).toContain('中国')
  country.type('US')
  country.dispatchEvent(new Event('blur'))
  await flush()
  expect(countries.hidden).toBe(true)
  expect(fetch).toHaveBeenCalledTimes(2)
})
