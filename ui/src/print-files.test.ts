import { expect, it } from 'vitest'
import { readPrintFile, printDownload, printPaperText } from './print-files'

const file = (content: unknown) => new File([JSON.stringify(content)], '本机文件.json')
const template = {
  format: 'qsl-print-template',
  version: 1,
  id: 'envelope',
  name: '三号信封',
  page: { width: 175, height: 125, printRotation: 90 },
  fields: [
    { name: '寄件地址', type: 'string', systemKey: 'sender.addressLine1' },
    {
      name: '发射地点',
      type: 'string',
      systemKey: 'qsos[1].stationLocation',
      qthPriority: ['myCityIntl', 'myGridsquare', 'myCity'],
    },
  ],
  assets: { stamp: { data: 'abc=', encoding: 'base64', mimeType: 'image/png' } },
}
const profile = {
  format: 'qsl-print-printer-profile',
  version: 2,
  backend: 'qt-native',
  media: {
    widthMm: 40,
    heightMm: 100,
    orientation: 'portrait',
    paperSource: 'driver-default',
    feedMode: 'manual-single',
  },
  driverSnapshot: { dpiX: 300, dpiY: 300, printableCommandRectMm: null },
  calibration: {
    model: 'translation-scale-y',
    safetyInsetMm: 1,
    scaleY: 1.01,
    measuredPaperRectMm: { x: 1, y: 1, width: 38, height: 98 },
    correctionMm: { x: 0, y: 0.1 },
    validatedAt: '2026-12-22T00:00:00Z',
  },
}

it('套打模板保留原始坐标、旋转和嵌入资源，移除本机标定引用', async () => {
  const upload = await readPrintFile(
    'templates',
    file({
      ...template,
      printerProfile: {
        id: 'private',
        file: '私人队列.printer.json',
        embedded: { printer: { queueName: '本机队列' } },
      },
    }),
  )
  expect(upload).toEqual({ content: template })
  const download = printDownload('templates', '路径/信封', upload.content)
  expect(download.filename).toMatch(/^[^/]+\.template\.json$/)
  expect(JSON.parse(await download.blob.text())).toEqual(template)
})

it.each([90, -90])(
  '预览显示模板旋转 %i° 后的物理尺寸，摘要及未旋转页面不再换边',
  (printRotation) => {
    expect(printPaperText({ ...template.page, printRotation })).toBe(
      `125 × 175 mm · 旋转 ${printRotation}°`,
    )
    expect(printPaperText({ widthMm: 125, heightMm: 175 })).toBe('125 × 175 mm')
    expect(printPaperText({ width: 175, height: 125 })).toBe('175 × 125 mm')
  },
)

it('本机标定只带入允许共享的参数，型号仅从驱动名预填', async () => {
  const upload = await readPrintFile(
    'printer-profiles',
    file({
      ...profile,
      id: '本机ID',
      name: '私人标签',
      token: '本机凭据',
      printer: { driverName: '佳博', queueName: '财务室', portName: 'USB1' },
      media: { ...profile.media, insertionNote: '本机操作提示' },
      driverSnapshot: { ...profile.driverSnapshot, portName: 'USB1' },
      calibration: { ...profile.calibration, deviceLabel: '私人队列' },
    }),
  )
  expect(upload).toEqual({ content: profile, printerModel: '佳博' })
  const noDriver = await readPrintFile(
    'printer-profiles',
    file({
      ...profile,
      name: '本机名称',
      printer: { queueName: '队列名' },
    }),
  )
  expect(noDriver.printerModel).toBe('')
})

it.each(['0', '65535'])(
  '保留驱动纸源字符串 %s 和全部十页复测数据，不改动选定纸源',
  async (effectivePaperSource) => {
    const sheets = Array.from({ length: 10 }, (_, i) =>
      [
        [3, 4],
        [30, 4],
        [3, 90],
      ].map(([x, y]) => ({
        targetMm: [x, y],
        actualMm: [x + i / 100, y],
        residualMm: [i / 100, 0],
      })),
    )
    const content = {
      ...profile,
      driverSnapshot: { ...profile.driverSnapshot, effectivePaperSource },
      calibration: { ...profile.calibration, verification: { toleranceMm: 0.5, sheets } },
    }
    const upload = await readPrintFile('printer-profiles', file(content))
    expect(upload.content).toEqual(content)
    const download = printDownload('printer-profiles', 'LQ', upload.content)
    expect(JSON.parse(await download.blob.text())).toEqual(content)
  },
)

it('拒绝本机派生标定，快速复测时间不能将估算范围变成实测范围', async () => {
  const { measuredPaperRectMm, ...calibration } = profile.calibration
  for (const local of [
    {
      ...profile,
      version: 3,
      calibration: { ...calibration, estimatedPaperRectMm: measuredPaperRectMm },
    },
    { ...profile, version: 3 },
    { ...profile, calibration: { ...profile.calibration, derived: true } },
    {
      ...profile,
      calibration: { ...profile.calibration, estimatedPaperRectMm: measuredPaperRectMm },
    },
  ]) {
    await expect(readPrintFile('printer-profiles', file(local))).rejects.toThrow('仅限本机')
  }
})

it('已共享的标定可重新上传和下载，下载保留内容中的型号', async () => {
  const shared = { ...profile, printerModel: 'PR2E' }
  const download = printDownload('printer-profiles', shared.printerModel, shared)
  expect(download.filename).toMatch(/\.printer\.json$/)
  expect(JSON.parse(await download.blob.text())).toEqual(shared)
  expect(await readPrintFile('printer-profiles', file(shared))).toEqual({
    content: profile,
    printerModel: 'PR2E',
  })
})

it('拒绝同一对象中会被 JSON.parse 覆盖的字段，允许字符串中的冒号及不同对象中的同名字段', async () => {
  const invalid = new File(
    ['{"format":"qsl-print-template","name":"信封","page":{"width":1,"w\\u0069dth":2}}'],
    'repeated.json',
  )
  await expect(readPrintFile('templates', invalid)).rejects.toThrow('重复字段')
  const content = { ...template, name: '标签："纸型":\\', fields: [{ name: 'sender' }] }
  expect(await readPrintFile('templates', file(content))).toEqual({ content })
})

it('仅允许已复测且有实测范围的标定文件', async () => {
  for (const key of ['validatedAt', 'measuredPaperRectMm']) {
    const calibration = { ...profile.calibration, [key]: null }
    await expect(
      readPrintFile('printer-profiles', file({ ...profile, calibration })),
    ).rejects.toThrow('复测')
  }
})

it('拦截格式错误、损坏的 UTF-8、非有限数和过大文件', async () => {
  await expect(readPrintFile('templates', file(profile))).rejects.toThrow('模板')
  await expect(readPrintFile('printer-profiles', file(template))).rejects.toThrow('标定')
  await expect(readPrintFile('templates', new File([Uint8Array.of(0xff)], 'x'))).rejects.toThrow(
    'UTF-8',
  )
  await expect(readPrintFile('templates', new File(['{"version":1e400}'], 'x'))).rejects.toThrow(
    '数值',
  )
  await expect(
    readPrintFile('templates', new File([new Uint8Array(8 * 1024 * 1024 + 1)], 'x')),
  ).rejects.toThrow('8 MiB')
})
