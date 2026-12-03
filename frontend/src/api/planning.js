/**
 * 读取或重新生成当前规格的计划，同时取得编辑版本和可选素材。
 *
 * @param {string} importId 商品导入标识
 * @param {string} skuId 选定规格
 * @param {'read'|'create'} action 读取或生成计划
 * @param {AbortSignal} [signal] 切换规格时停止等待本次编排的请求
 * @returns {Promise<object|null>} 工作台状态，尚无计划时为空
 */
export async function requestImagePlan(importId, skuId, action, signal) {
  const skuPath = `/api/imports/${encodeURIComponent(importId)}/skus/${encodeURIComponent(skuId)}`
  if (action === 'create') {
    await readPlanResponse(await fetch(`${skuPath}/plan`, { method: 'POST', signal }))
  }
  const response = await fetch(`${skuPath}/plan/editor`, { signal })
  if (response.status === 404) {
    return null
  }
  return { ...await readPlanResponse(response), skuPath }
}

/**
 * 保存或还原指定图卡，使用打开编辑器时的版本防止覆盖并发修改。
 *
 * @param {object} current 已加载的计划及其版本
 * @param {string} imageId 当前图卡编号
 * @param {object|null} image 单图草稿，恢复原文时传 null
 * @returns {Promise<object>} 生效后的工作台状态
 */
export async function updateImagePlan(current, imageId, image) {
  const endpoint = `${current.skuPath}/plan/images/${encodeURIComponent(imageId)}`
  let response
  if (image === null) {
    const query = new URLSearchParams({ revision: current.revision })
    response = await fetch(`${endpoint}?${query}`, { method: 'DELETE' })
  } else {
    response = await fetch(endpoint, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ revision: current.revision, image }),
    })
  }
  return { ...await readPlanResponse(response), skuPath: current.skuPath }
}

/**
 * 解析规划接口的结果，将版本冲突或字段错误显示给用户。
 *
 * @param {Response} response 后端响应
 * @returns {Promise<object>} 解析后的计划或编辑状态
 */
async function readPlanResponse(response) {
  if (!response.ok) {
    let message = `套图规划请求失败（HTTP ${response.status}）`
    if (response.headers.get('content-type')?.includes('json')) {
      const problem = await response.json()
      message = problem.detail || message
    }
    throw new Error(message)
  }
  return response.json()
}
