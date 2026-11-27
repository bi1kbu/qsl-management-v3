import { isAxiosError } from 'axios'

export interface RequestFailure {
  forbidden: boolean
  message: string
  status?: number
  code?: string
}

export function requestFailure(error: unknown): RequestFailure {
  if (isAxiosError<{ message?: string; code?: string }>(error)) {
    const status = error.response?.status
    const data = error.response?.data
    if (status === 401 || status === 403) {
      return { forbidden: true, status, message: '当前账号无权访问此内容，请联系呼号管理员。' }
    }
    return {
      forbidden: false,
      status,
      message: data?.message || '请求失败，请检查网络后重试。',
      ...(typeof data?.code === 'string' ? { code: data.code } : {}),
    }
  }
  return {
    forbidden: false,
    message: error instanceof Error ? error.message : '请求失败，请重试。',
  }
}

export function writeFailure(error: unknown): RequestFailure {
  const failure = requestFailure(error)
  if (!failure.forbidden && (failure.status === undefined || failure.status >= 500)) {
    return {
      ...failure,
      message: `${failure.message} 保存结果尚未确认，操作可能已经生效。填写的内容已保留，请刷新核对记录和审计状态。`,
    }
  }
  return failure
}
