/** 只交付完整的 SSE 帧。断流时舍弃半帧，续订仍从上一个已处理的编号开始。 */
export async function readSse(
  body: ReadableStream<Uint8Array>,
  consume: (data: string, event: string, id: string) => boolean | void,
  signal?: AbortSignal
) {
  const reader = body.getReader()
  const stop = () => { void reader.cancel().catch(() => {}) }
  signal?.addEventListener('abort', stop, { once: true })
  const decoder = new TextDecoder()
  let buffer = ''
  let event = 'message'
  let id = ''
  let lines: string[] = []
  try {
    while (true) {
      if (signal?.aborted) return false
      const { done, value } = await reader.read()
      if (done) return false
      buffer += decoder.decode(value, { stream: true })
      let end: number
      while ((end = buffer.indexOf('\n')) >= 0) {
        const line = buffer.slice(0, end).replace(/\r$/, '')
        buffer = buffer.slice(end + 1)
        if (!line) {
          if (lines.length && consume(lines.join('\n'), event, id)) return true
          event = 'message'
          id = ''
          lines = []
          continue
        }
        if (line.startsWith(':')) continue
        const colon = line.indexOf(':')
        const key = colon < 0 ? line : line.slice(0, colon)
        const data = colon < 0 ? '' : line.slice(colon + 1).replace(/^ /, '')
        if (key === 'event') event = data
        if (key === 'id' && !data.includes('\0')) id = data
        if (key === 'data') lines.push(data)
      }
    }
  } finally {
    signal?.removeEventListener('abort', stop)
    await reader.cancel().catch(() => {})
  }
}
