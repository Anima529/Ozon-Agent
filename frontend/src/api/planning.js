/**
 * 读取已保存的套图计划，或为固定规格生成一份新计划。
 *
 * @param {string} importId 商品导入标识
 * @param {string} skuId 选定规格
 * @param {'read'|'create'} action 读取或生成计划
 * @returns {Promise<object|null>} 计划及素材基地址，尚无已保存计划时为空
 */
export async function requestImagePlan(importId, skuId, action) {
  const skuPath = `/api/imports/${encodeURIComponent(importId)}/skus/${encodeURIComponent(skuId)}`
  const method = action === 'create' ? 'POST' : 'GET'
  const response = await fetch(`${skuPath}/plan`, { method })
  if (action === 'read' && response.status === 404) {
    return null
  }
  if (!response.ok) {
    let message = `套图规划失败（HTTP ${response.status}）`
    if (response.headers.get('content-type')?.includes('json')) {
      const problem = await response.json()
      message = problem.detail || message
    }
    throw new Error(message)
  }

  return {
    plan: await response.json(),
    skuPath,
  }
}
