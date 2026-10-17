// 失败后重试同一内容使用同一请求标识；编辑内容则成为新的保存请求。
export function createSubmission() {
  let previous: { body: string; requestId: string } | undefined
  return {
    forBody(body: unknown) {
      const serialized = JSON.stringify(body)
      if (!previous || serialized !== previous.body) {
        previous = { requestId: crypto.randomUUID(), body: serialized }
      }
      return previous.requestId
    },
    reset() {
      previous = undefined
    },
  }
}
