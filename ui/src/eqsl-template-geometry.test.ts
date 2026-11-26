import { describe, expect, it } from 'vitest'
import { eqslPointerDelta, moveEqslBox, resizeEqslBox } from './eqsl-template-geometry'

describe('电子卡画布坐标操作', () => {
  const canvas = { width: 1200, height: 800 }
  const box = { x: 100, y: 200, width: 300, height: 150 }

  it('按显示尺寸转换移动距离，不把缩放后的屏幕像素写入模板', () => {
    const delta = eqslPointerDelta(30, -20, { width: 600, height: 400 }, canvas)
    expect(moveEqslBox(box, delta.x, delta.y, canvas)).toEqual({ ...box, x: 160, y: 160 })
    expect(eqslPointerDelta(30, 20, { width: 400, height: 400 }, canvas)).toEqual({ x: 90, y: 40 })
  })

  it('拖到边缘时保持框尺寸并限制位置，不修改起始布局', () => {
    expect(moveEqslBox(box, -999, 9999, canvas)).toEqual({ ...box, x: 0, y: 650 })
    expect(moveEqslBox(box, 9999, -999, canvas)).toEqual({ ...box, x: 900, y: 0 })
    expect(box).toEqual({ x: 100, y: 200, width: 300, height: 150 })
  })

  it('右下角缩放保留位置，最小一像素且不会越过画布', () => {
    expect(resizeEqslBox(box, -999, -999, canvas)).toEqual({ ...box, width: 1, height: 1 })
    expect(resizeEqslBox(box, 9999, 9999, canvas)).toEqual({ ...box, width: 1100, height: 600 })
  })

  it('无布局尺寸时不生成无穷大坐标，数值精调保留整数像素', () => {
    expect(eqslPointerDelta(10, 10, { width: 0, height: 0 }, canvas)).toEqual({ x: 0, y: 0 })
    expect(moveEqslBox(box, 0.8, -0.6, canvas)).toEqual({ ...box, x: 101, y: 199 })
  })
})
