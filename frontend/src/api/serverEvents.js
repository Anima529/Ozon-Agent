/**
 * 从 fetch 响应逐条读取完整的 SSE 事件，支持中文和 JSON 跨网络数据块拆分。
 *
 * @param {Response} response 已建立的事件流连接
 * @yields {{name: string, payload: object}} 当前完整事件
 */
export async function* readServerEvents(response) {
  const reader = response.body.pipeThrough(new TextDecoderStream()).getReader()
  const separator = /\r?\n\r?\n/
  let buffer = ''
  try {
    while (true) {
      const { value, done } = await reader.read()
      if (done) {
        break
      }
      buffer += value
      let boundary = separator.exec(buffer)
      while (boundary) {
        const event = readEvent(buffer.slice(0, boundary.index))
        buffer = buffer.slice(boundary.index + boundary[0].length)
        yield event
        boundary = separator.exec(buffer)
      }
    }
  } finally {
    reader.releaseLock()
  }
}

/**
 * 解析完整的事件块，保留跨网络数据块拆分的中文和 JSON。
 *
 * @param {string} block 一个完整的服务端事件
 * @returns {{name: string, payload: object|null}} 事件类型及内容
 */
function readEvent(block) {
  let name = ''
  const data = []
  for (const line of block.split(/\r?\n/)) {
    if (line.startsWith('event:')) {
      name = line.slice(6).trim()
    } else if (line.startsWith('data:')) {
      data.push(line.slice(5).trimStart())
    }
  }
  return { name, payload: data.length ? JSON.parse(data.join('\n')) : null }
}
