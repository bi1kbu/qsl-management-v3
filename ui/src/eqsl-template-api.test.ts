import { axiosInstance } from '@halo-dev/api-client'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { eqslTemplateApi, type EqslPreviewInput } from './eqsl-template-api'
import { requestFailure } from './request-failure'

vi.mock('@halo-dev/api-client', () => ({ axiosInstance: { post: vi.fn() } }))
afterEach(() => vi.clearAllMocks())
const input: EqslPreviewInput = {
  qsoId: 'synthetic-qso',
  imageAttachmentName: 'synthetic-image',
  layout: { width: 1200, height: 800, backgroundFit: 'COVER', elements: [] },
}

describe('电子卡预览的图片与错误响应边界', () => {
  it('从Blob错误体恢复文本框诊断，保留HTTP状态供现有错误呈现使用', async () => {
    const error = {
      isAxiosError: true,
      response: {
        status: 422,
        data: new Blob([JSON.stringify({ message: '文本框 title 超出高度', status: 422 })], {
          type: 'application/json',
        }),
      },
    }
    vi.mocked(axiosInstance.post).mockRejectedValueOnce(error)
    try {
      await eqslTemplateApi.preview('instance', input, new AbortController().signal)
    } catch (cause) {
      expect(cause).toBe(error)
      expect(requestFailure(cause)).toEqual({
        forbidden: false,
        status: 422,
        message: '文本框 title 超出高度',
      })
      return
    }
    throw new Error('预期返回预览失败')
  })

  it.each(['not-json', 'null'])(
    '不可解析或无结构的错误体仍明确失败，不冒充空图：%s',
    async (body) => {
      const error = { isAxiosError: true, response: { status: 500, data: new Blob([body]) } }
      vi.mocked(axiosInstance.post).mockRejectedValueOnce(error)
      try {
        await eqslTemplateApi.preview('instance', input, new AbortController().signal)
      } catch (cause) {
        expect(requestFailure(cause).message).toContain('预览未能打开，请稍后重试')
        expect(requestFailure(cause).status).toBe(500)
        return
      }
      throw new Error('预期返回预览失败')
    },
  )
})
