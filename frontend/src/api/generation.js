import { readServerEvents } from './serverEvents.js'

/**
 * 用一个连接提交选定图片，服务端同时处理整批并逐图返回成图与质检进度。
 *
 * @param {string} skuPath 当前选定规格
 * @param {string} version 当前计划摘要
 * @param {string} action GENERATE、QUERY 或 REVIEW
 * @param {string[]} imageIds 本轮实际需要处理的图片
 * @param {function} onImage 更新对应单图的回调
 * @param {AbortSignal} signal 离开工作台时释放进度连接
 */
export async function streamImageBatch(skuPath, version, action, imageIds, onImage, signal) {
  const query = new URLSearchParams({ version, action })
  const response = await fetch(`${skuPath}/generation/batch?${query}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream, application/problem+json' },
    body: JSON.stringify(imageIds),
    signal,
  })
  if (!response.ok) {
    await readGenerationResponse(response)
  }
  for await (const event of readServerEvents(response)) {
    if (event.name === 'complete') {
      return
    }
    if (event.name === 'image') {
      onImage(event.payload)
    }
  }
  throw new Error('进度连接已中断，请查看已保存的单图结果。')
}

/**
 * 加载当前套图进度或推进固定版本下的一张图。
 *
 * @param {string} skuPath 当前规格的 API 根路径
 * @param {string|undefined} imageId 指定时推进该图，否则只读取状态
 * @param {string|undefined} version 当前套图版本
 * @param {object|undefined} layout 当前单图的原图排版配置，指定时只进行本地排版
 * @param {boolean} modelFinal 是否为已有历史图启动模型整图生成
 * @returns {Promise<object>} 当前计划或单图的状态
 */
export async function requestGeneration(skuPath, imageId, version, layout, modelFinal = false) {
  let path = `${skuPath}/generation`
  const options = {}
  if (imageId) {
    const imagePath = `/${encodeURIComponent(imageId)}`
    if (layout) {
      path += `${imagePath}/layout`
      options.method = 'PUT'
      options.headers = { 'Content-Type': 'application/json' }
      options.body = JSON.stringify(layout)
    } else {
      path += imagePath
      options.method = 'POST'
    }
    path += `?version=${encodeURIComponent(version)}`
    if (!layout && modelFinal) {
      path += '&modelFinal=true'
    }
  }

  return readGenerationResponse(await fetch(path, options))
}

/**
 * 提交选定图片的一次明确重生成，并携带旧版本和本次点击编号。
 *
 * @param {string} skuPath 当前规格的 API 根路径
 * @param {string} imageId 要重新生成的图片编号
 * @param {string} version 当前套图版本
 * @param {string} attemptId 用户看到的单图旧操作版本
 * @param {string} revisionId 本次重生成的独立操作编号
 * @param {boolean} replacePending 用户是否确认另行提交尚在等待结果的原操作
 * @returns {Promise<object>} 新版或已经提交过的版本状态
 */
export async function requestRegeneration(skuPath, imageId, version, attemptId, revisionId, replacePending = false) {
  const query = new URLSearchParams({ version, attemptId, revisionId })
  const action = replacePending ? 'resubmit' : 'regenerate'
  const path = `${skuPath}/generation/${encodeURIComponent(imageId)}/${action}?${query}`
  return readGenerationResponse(await fetch(path, { method: 'POST' }))
}

/**
 * 发起或恢复一个已完成版本的质检，明确重试时才重新审核技术失败的图片。
 *
 * @param {string} skuPath 当前规格的 API 根路径
 * @param {string} imageId 要质检的图片编号
 * @param {string} version 当前套图计划版本
 * @param {string} revision 已发布的成图版本
 * @param {boolean} retry 是否重新尝试失败的审核
 * @returns {Promise<object>} 对应成图的质检结果
 */
export async function requestImageReview(skuPath, imageId, version, revision, retry) {
  const query = new URLSearchParams({ version, revision, retry })
  const path = `${skuPath}/generation/${encodeURIComponent(imageId)}/review?${query}`
  return readGenerationResponse(await fetch(path, { method: 'POST' }))
}

/**
 * 保存当前版本的一条质检意见，恢复原文也使用同一接口并检查编辑前的值。
 *
 * @param {string} skuPath 当前规格的 API 根路径
 * @param {string} imageId 单图编号
 * @param {string} version 套图计划版本
 * @param {string} revision 已发布的成图版本
 * @param {string} issueId 跨编辑和删除保持稳定的问题编号
 * @param {object} edit 编辑前后的完整意见及原模型报告审核时间
 * @returns {Promise<object>} 保存后的完整报告
 */
export async function saveReviewIssue(skuPath, imageId, version, revision, issueId, edit) {
  const query = new URLSearchParams({ version, revision })
  const path = `${skuPath}/generation/${encodeURIComponent(imageId)}/review/entries/${encodeURIComponent(issueId)}?${query}`
  const response = await fetch(path, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(edit),
  })
  return readGenerationResponse(response)
}

/**
 * 下载固定套图版本的 ZIP，并复用接口错误提示处理缺图或状态变化。
 *
 * @param {string} skuPath 当前规格的 API 根路径
 * @param {string} version 要导出的套图计划版本
 * @param {boolean} includeWarnings 是否下载含待处理项的套图
 * @returns {Promise<{file: Blob, fileName: string}>} 套图压缩包与服务端文件名
 */
export async function downloadImageSet(skuPath, version, includeWarnings) {
  const query = new URLSearchParams({ version, includeWarnings })
  const response = await fetch(`${skuPath}/generation/download?${query}`)
  if (!response.ok) {
    await readGenerationResponse(response)
  }
  const disposition = response.headers.get('content-disposition') ?? ''
  const fileName = disposition.match(/filename="([A-Za-z0-9_-]+\.zip)"/i)?.[1] ?? 'ozon-images.zip'
  return {
    file: await response.blob(),
    fileName,
  }
}

/**
 * 读取生成接口结果，保留后端提供的具体错误。
 *
 * @param {Response} response 工作台请求收到的响应
 * @returns {Promise<object>} 单图进度或当前计划状态
 */
async function readGenerationResponse(response) {
  if (!response.ok) {
    let message = `图片生成操作失败（HTTP ${response.status}）`
    if (response.headers.get('content-type')?.includes('json')) {
      const problem = await response.json()
      message = problem.detail || message
    }
    throw new Error(message)
  }
  return response.json()
}
