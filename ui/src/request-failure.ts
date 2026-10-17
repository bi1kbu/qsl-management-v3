import { isAxiosError } from 'axios'

export interface RequestFailure {
  forbidden: boolean
  message: string
}

export function requestFailure(error: unknown): RequestFailure {
  if (isAxiosError<{ message?: string }>(error)) {
    const status = error.response?.status
    if (status === 401 || status === 403) {
      return { forbidden: true, message: '当前账号无权访问此内容，请联系呼号管理员。' }
    }
    return {
      forbidden: false,
      message: error.response?.data.message || '请求失败，请检查网络后重试。',
    }
  }
  return {
    forbidden: false,
    message: error instanceof Error ? error.message : '请求失败，请重试。',
  }
}
