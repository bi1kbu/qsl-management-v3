import { isAxiosError } from 'axios'

export interface RequestFailure {
  forbidden: boolean
  message: string
  status?: number
}

export function requestFailure(error: unknown): RequestFailure {
  if (isAxiosError<{ message?: string }>(error)) {
    const status = error.response?.status
    if (status === 401 || status === 403) {
      return { forbidden: true, status, message: '当前账号无权访问此内容，请联系呼号管理员。' }
    }
    return {
      forbidden: false,
      status,
      message: error.response?.data.message || '请求失败，请检查网络后重试。',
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
      message: `${failure.message} 保存结果尚未确认，数据可能已经写入。输入已保留，请重新读取核对实际记录及待补审计。`,
    }
  }
  return failure
}
