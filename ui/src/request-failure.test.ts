import { describe, expect, it } from 'vitest'
import { writeFailure } from './request-failure'

const response = (status: number, message: string) => ({
  isAxiosError: true,
  response: { status, data: { message } },
})

describe('业务写入结果提示', () => {
  it('审计或持久化失败不能被表述为业务未保存', () => {
    const result = writeFailure(response(503, '审计尚未完成'))
    expect(result.status).toBe(503)
    expect(result.message).toContain('操作可能已经生效')
    expect(result.message).toContain('填写的内容已保留')
    expect(result.message).toContain('请刷新核对记录和审计状态')
  })

  it('网络中断同样不能确定提交是否生效', () => {
    expect(writeFailure(new Error('网络中断')).message).toContain('保存结果尚未确认')
  })

  it('版本冲突保留服务端明确拒绝原因；拒绝权限继续标记便于清除页面数据', () => {
    expect(writeFailure(response(409, '版本已变化，请重新读取')).message).toBe(
      '版本已变化，请重新读取',
    )
    expect(writeFailure(response(403, '禁止访问')).forbidden).toBe(true)
  })
})
