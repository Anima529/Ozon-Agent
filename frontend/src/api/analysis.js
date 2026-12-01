/**
 * 发起或读取选定规格的商品理解报告。无历史报告时返回空值。
 *
 * @param {string} importId 导入记录标识
 * @param {string} skuId 选定规格
 * @param {'read'|'text'} mode 读取报告或提取文字事实
 * @returns {Promise<object|null>} 报告及素材访问路径
 */
export async function requestProductAnalysis(importId, skuId, mode) {
  const skuPath = `/api/imports/${encodeURIComponent(importId)}/skus/${encodeURIComponent(skuId)}`
  const path = `${skuPath}/analysis`
  const response = mode === 'read'
    ? await fetch(path)
    : await fetch(path, { method: 'POST' })

  if (mode === 'read' && response.status === 404) {
    return null
  }
  if (!response.ok) {
    let message = `商品理解失败（HTTP ${response.status}）`
    if (response.headers.get('content-type')?.includes('json')) {
      const problem = await response.json()
      message = problem.message || message
    }
    throw new Error(message)
  }
  return {
    report: await response.json(),
    skuPath,
  }
}

/**
 * 启动视觉分析，并在每批到达时把事实快照交给工作台。
 *
 * @param {string} importId 导入记录标识
 * @param {string} skuId 选定规格
 * @param {function} onProgress 每个可显示快照的回调
 * @returns {Promise<object>} 保存成功的最终报告及素材路径
 */
export async function streamProductAnalysis(importId, skuId, onProgress) {
  const skuPath = `/api/imports/${encodeURIComponent(importId)}/skus/${encodeURIComponent(skuId)}`
  const response = await fetch(`${skuPath}/analysis/stream`, {
    method: 'POST',
    headers: { Accept: 'text/event-stream' },
  })
  if (!response.ok || !response.body) {
    throw new Error(`无法启动多模态分析（HTTP ${response.status}）`)
  }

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
        const event = readAnalysisEvent(buffer.slice(0, boundary.index))
        buffer = buffer.slice(boundary.index + boundary[0].length)
        if (event.name === 'failure') {
          throw new Error(event.payload.message)
        }
        if (event.name === 'complete') {
          return { report: event.payload, skuPath }
        }
        if (event.name === 'progress') {
          onProgress({ report: event.payload, skuPath })
        }
        boundary = separator.exec(buffer)
      }
    }
    throw new Error('分析结果连接已中断。再次分析时会复用已保存的图片。')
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
function readAnalysisEvent(block) {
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
