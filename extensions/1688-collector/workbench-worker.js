import { collectRegisteredOffer } from './background.js'

const WORKBENCH_PORTS = new Set(['5173', '4173', '8080'])
const PAGE_WAIT_MS = 120_000
const busyTabs = new Set()

/**
 * 只接受本机工作台顶层页面发来的商品编号，目标地址始终由扩展构造。
 * @param {object} sender Chrome 提供的发送方信息
 * @returns {boolean} 是否来自允许的工作台
 */
function isWorkbench(sender) {
  if (!Number.isInteger(sender.tab?.id) || sender.frameId !== 0 || !sender.url) {
    return false
  }
  const url = new URL(sender.url)
  return url.protocol === 'http:'
    && ['localhost', '127.0.0.1'].includes(url.hostname)
    && WORKBENCH_PORTS.has(url.port)
    && sender.origin === url.origin
}

/**
 * 在后台标签页采集商品。用户主动切到商品页时保留该页，由用户决定何时返回工作台。
 * @param {object} workbench 发起导入的工作台标签
 * @param {string} offerId 已校验的商品编号
 * @returns {Promise<object>} 题目采集器从本次详情页提取的标准商品 JSON
 */
async function collectOffer(workbench, offerId) {
  const url = 'https://detail.1688.com/offer/' + offerId + '.html'
  const tab = await chrome.tabs.create({
    url,
    windowId: workbench.windowId,
    openerTabId: workbench.id,
    active: false,
  })
  const deadline = Date.now() + PAGE_WAIT_MS
  while (Date.now() < deadline) {
    let page
    try {
      page = await chrome.tabs.get(tab.id)
    } catch {
      throw new Error('商品标签页已关闭。请重新导入链接，并在采集完成前保留该页面。')
    }
    // 登录跳转期间可能读不到地址。只有回到最初的商品并加载完成，才读取商品数据。
    if (page.status === 'complete' && page.url?.split(/[?#]/)[0] === url) {
      const result = await collectRegisteredOffer(tab.id, offerId)
      if (result?.success) {
        // 关闭前重新读取标签状态，避免打断正在看商品或刚完成验证的用户。
        const latest = await chrome.tabs.get(tab.id).catch(() => null)
        if (latest && !latest.active && latest.url === page.url) {
          await chrome.tabs.remove(tab.id).catch(() => {})
        }
        return result.data
      }
      if (result && result.status !== 'needs_user_verification') {
        throw new Error('1688 商品采集失败：' + (result.error || '页面未返回完整商品资料'))
      }
    }
    await new Promise(resolve => setTimeout(resolve, 1000))
  }
  throw new Error('等待商品页超时。请确认 1688 详情可以正常打开，完成登录或验证后重新导入。')
}

/**
 * 每个工作台标签同一时间只执行一次采集，成功或失败都通过原请求回传。
 * @param {object} message 仅包含采集操作及商品编号
 * @param {object} sender Chrome 提供的工作台来源
 * @param {Function} respond 将结果交还发起请求的页面
 * @returns {boolean} 异步采集时保持消息通道打开
 */
function handleWorkbenchRequest(message, sender, respond) {
  if (!isWorkbench(sender) || message?.action !== 'collectOffer'
      || typeof message.offerId !== 'string' || !/^[1-9]\d{5,19}$/.test(message.offerId)) {
    respond({ error: '请从本机工作台（端口 5173、4173 或 8080）导入有效的 1688 商品链接。' })
    return false
  }
  const tabId = sender.tab.id
  if (busyTabs.has(tabId)) {
    respond({ error: '已有商品正在采集，请等待本次导入结束。' })
    return false
  }
  busyTabs.add(tabId)
  collectOffer(sender.tab, message.offerId)
    .then(data => respond({ data }), failure => respond({ error: failure.message }))
    .finally(() => busyTabs.delete(tabId))
  return true
}

chrome.runtime.onMessageExternal.addListener(handleWorkbenchRequest)
