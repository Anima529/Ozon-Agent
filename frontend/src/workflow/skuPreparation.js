const retryDelayMs = 1500

/**
 * 执行选定 SKU 的一个准备阶段。首次失败后留出短暂恢复时间，只再试本阶段一次。
 * @param {function(AbortSignal): Promise<boolean>} prepare 面板操作，只有本阶段的结果完整时才返回成功
 * @param {AbortSignal} signal 换款或离开工作台时取消后续操作
 * @param {function} onRetry 将本阶段的重试状态显示在工作台
 * @returns {Promise<boolean>} 可以进入下一阶段时为真，阶段失败或流程已取消时为假
 */
export async function runPreparationStep(prepare, signal, onRetry) {
  if (signal.aborted) {
    return false
  }
  const completed = await prepare(signal)
  if (signal.aborted || completed) {
    return !signal.aborted && completed
  }
  onRetry()
  await new Promise(resolve => setTimeout(resolve, retryDelayMs))
  if (signal.aborted) {
    return false
  }
  const recovered = await prepare(signal)
  return !signal.aborted && recovered
}
