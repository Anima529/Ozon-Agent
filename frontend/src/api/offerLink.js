// 对应适配版 manifest.json 的公钥，保证不同电脑安装后得到相同的扩展 ID。
const COLLECTOR_ID = 'iefaekdljmhjeaphahbogcnmmoolmlok'
const INSTALL_HELP = '请在当前 Chrome 或 Edge 的扩展管理页加载仓库目录 extensions/1688-collector，然后刷新工作台。'

/**
 * 从桌面或移动版详情链接取得商品编号，分享参数不参与采集。
 * @param {string} value 用户粘贴的商品链接
 * @returns {string} 用于定位桌面详情页的商品编号
 */
export function parseOfferLink(value) {
  const url = URL.canParse(value) ? new URL(value) : null
  const match = url?.pathname.match(/^\/offer\/([1-9]\d{5,19})\.html$/)
  if (!match || !['http:', 'https:'].includes(url.protocol)
      || !['detail.1688.com', 'm.1688.com'].includes(url.hostname)
      || url.username || url.password || url.port) {
    throw new Error('请输入 1688 商品详情链接，例如 https://detail.1688.com/offer/商品编号.html。')
  }
  return match[1]
}

/**
 * 请求同一浏览器中的采集器读取当前商品，校对来源后交给既有文件导入接口。
 * @param {string} link 工作台输入的详情页链接
 * @returns {Promise<File>} 含真实采集数据的内存文件，用户无需另行下载
 */
export async function collectOfferFile(link) {
  const offerId = parseOfferLink(link.trim())
  const runtime = globalThis.chrome?.runtime
  if (!runtime?.sendMessage) {
    throw new Error(INSTALL_HELP)
  }
  let result
  try {
    result = await runtime.sendMessage(COLLECTOR_ID, { action: 'collectOffer', offerId })
  } catch (failure) {
    if (/port closed|channel closed/i.test(failure.message)) {
      throw new Error('浏览器与采集器的连接已中断。请保留工作台和商品标签页，再试一次。')
    }
    throw new Error('无法连接本机采集器。' + INSTALL_HELP)
  }
  if (result?.error) {
    throw new Error(result.error)
  }
  const data = result?.data
  if (data?.offerId !== offerId || data.sourceUrl !== 'https://detail.1688.com/offer/' + offerId + '.html') {
    throw new Error('采集结果与输入的商品链接不一致，请重新导入。')
  }
  return new File([JSON.stringify(data)], '1688-' + offerId + '.json', { type: 'application/json' })
}
