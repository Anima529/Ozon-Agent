import assert from 'node:assert/strict'
import test from 'node:test'
import { runPreparationStep } from '../src/workflow/skuPreparation.js'

/** 记录单个阶段的执行次序，区分直接成功、重试恢复和连续失败。 */
test('准备阶段成功后推进，连续两次失败后交给人工', async () => {
  for (const outcomes of [[true], [false, true], [false, false]]) {
    const events = []
    let calls = 0
    const controller = new AbortController()
    const completed = await runPreparationStep(async () => {
      events.push('执行')
      return outcomes[calls++]
    }, controller.signal, () => events.push('自动重试'))
    assert.equal(completed, outcomes.at(-1))
    assert.deepEqual(events, outcomes.length === 1 ? ['执行'] : ['执行', '自动重试', '执行'])
  }
})

/** 换款时即使旧操作晚返回或原本要重试，也不能再推进该规格。 */
test('换款后旧规格停止重试和推进', async () => {
  for (const cancelOnRetry of [false, true]) {
    const controller = new AbortController()
    let calls = 0
    const completed = await runPreparationStep(async () => {
      calls++
      if (!cancelOnRetry) {
        controller.abort()
      }
      return !cancelOnRetry
    }, controller.signal, () => controller.abort())
    assert.equal(completed, false)
    assert.equal(calls, 1)
  }
})
