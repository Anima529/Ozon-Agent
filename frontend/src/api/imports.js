/** 以 multipart 上传插件导出文件，并返回商品摘要或后端校验错误。 */
export async function importProduct(file) {
  const form = new FormData()
  form.append('file', file)
  
  const response = await fetch('/api/imports', {
    method: 'POST',
    body: form,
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
