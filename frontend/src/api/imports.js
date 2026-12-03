/**
 * 提交链接采集器返回的完整快照，让后端保存原文并解析可选规格。
 * @param {object} snapshot 本次链接对应的商品 JSON
 * @returns {Promise<object>} 导入编号、商品摘要和规格列表
 */
export async function importProduct(snapshot) {
  const response = await fetch('/api/imports', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(snapshot),
  })
  if (!response.ok) {
    let message = `导入失败（HTTP ${response.status}）`
    try {
      const problem = await response.json()
      if (problem.message) {
        message = problem.message
      }
    } catch {
      // 代理可能返回纯文本错误页，此时保留 HTTP 状态提示。
    }
    throw new Error(message)
  }
  return response.json()
}

/** 为指定导入和 SKU 获取本地规格图，并返回来源记录与预览地址。 */
export async function prepareSkuAsset(importId, skuId) {
  const path = `/api/imports/${encodeURIComponent(importId)}/skus/${encodeURIComponent(skuId)}/asset`
  const response = await fetch(path, { method: 'POST' })
  if (!response.ok) {
    let message = `素材准备失败（HTTP ${response.status}）`
    if (response.headers.get('content-type')?.includes('json')) {
      const problem = await response.json()
      message = problem.message || message
    }
    throw new Error(message)
  }
  const asset = await response.json()
  return { ...asset, previewUrl: path }
}

/**
 * 准备或读取指定规格的素材清单。查询未准备的规格时返回空值。
 *
 * @param {string} importId 采集快照 ID
 * @param {string} skuId 选定规格的 ID
 * @param {boolean} prepare 是否执行下载及落盘
 * @param {AbortSignal} [signal] 离开当前规格时停止接收结果
 * @returns {Promise<object|null>} 素材清单和本地预览地址
 */
export async function requestMaterialBundle(importId, skuId, prepare, signal) {
  const skuPath = `/api/imports/${encodeURIComponent(importId)}/skus/${encodeURIComponent(skuId)}`
  const bundlePath = `${skuPath}/material-bundle`
  const response = await fetch(bundlePath, { method: prepare ? 'POST' : 'GET', signal })
  if (!prepare && response.status === 404) {
    return null
  }
  if (!response.ok) {
    let message = `素材包读取失败（HTTP ${response.status}）`
    if (response.headers.get('content-type')?.includes('json')) {
      const problem = await response.json()
      message = problem.message || message
    }
    throw new Error(message)
  }
  return {
    bundle: await response.json(),
    originalUrl: `${skuPath}/asset`,
    candidateBaseUrl: bundlePath,
  }
}
