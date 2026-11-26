export interface EqslBoxGeometry {
  x: number
  y: number
  width: number
  height: number
}
export interface EqslCanvasSize {
  width: number
  height: number
}

/** Convert pointer movement in the displayed canvas to image pixels, including non-square scaling. */
export function eqslPointerDelta(
  dx: number,
  dy: number,
  display: EqslCanvasSize,
  canvas: EqslCanvasSize,
) {
  if (display.width <= 0 || display.height <= 0) return { x: 0, y: 0 }
  return { x: (dx * canvas.width) / display.width, y: (dy * canvas.height) / display.height }
}

export function moveEqslBox(
  box: EqslBoxGeometry,
  dx: number,
  dy: number,
  canvas: EqslCanvasSize,
): EqslBoxGeometry {
  return {
    ...box,
    x: Math.round(Math.max(0, Math.min(canvas.width - box.width, box.x + dx))),
    y: Math.round(Math.max(0, Math.min(canvas.height - box.height, box.y + dy))),
  }
}

export function resizeEqslBox(
  box: EqslBoxGeometry,
  dx: number,
  dy: number,
  canvas: EqslCanvasSize,
): EqslBoxGeometry {
  return {
    ...box,
    width: Math.round(Math.max(1, Math.min(canvas.width - box.x, box.width + dx))),
    height: Math.round(Math.max(1, Math.min(canvas.height - box.y, box.height + dy))),
  }
}
