import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createHash } from 'node:crypto'
import test from 'node:test'
import { collectOffer, parseOfferLink } from '../src/api/offerLink.js'

const offerId = '1032151443349'
const canonical = 'https://detail.1688.com/offer/' + offerId + '.html'
const manifest = JSON.parse(readFileSync(new URL('../../extensions/1688-collector/manifest.json', import.meta.url)))
const keyHash = createHash('sha256').update(Buffer.from(manifest.key, 'base64')).digest('hex')
const extensionId = [...keyHash.slice(0, 32)].map(digit => 'abcdefghijklmnop'[parseInt(digit, 16)]).join('')

/** 检查分享参数和移动域名不会改变商品编号。 */
test('桌面与移动分享链接定位同一商品', () => {
  assert.equal(parseOfferLink(canonical + '?spm=share#picture'), offerId)
  assert.equal(parseOfferLink(canonical.replace('detail.', 'm.')), offerId)
})

/** 防止相似域名、凭证、异常端口和非详情路径触发采集。 */
test('拒绝与 1688 商品详情无关的链接', () => {
  for (const value of [
    canonical.replace('.com/', '.com.example/'),
    canonical.replace('detail.', 'name@detail.'),
    canonical.replace('.com/', '.com:8000/'),
    canonical.replace('/offer/', '/shop/'),
    'file:///offer/1032151443349.html',
    '非链接',
  ]) {
    assert.throws(() => parseOfferLink(value), /1688 商品详情链接/)
  }
})

/** 验证工作台调用仓库内的扩展，返回的 JSON 快照保留采集样本所有字段。 */
test('链接导入保留完整 JSON 快照', async t => {
  const snapshotUrl = new URL(
    '../../samples/outputs/1032151443349-6048243073245/input/product.json',
    import.meta.url,
  )
  const product = JSON.parse(readFileSync(snapshotUrl))
  const runtime = {
    /** 模拟扩展传回与本次商品匹配的采集结果。 */
    async sendMessage(id, request) {
      assert.equal(id, extensionId)
      assert.deepEqual(request, { action: 'collectOffer', offerId })
      return { data: product }
    },
  }
  Object.defineProperty(globalThis, 'chrome', { value: { runtime }, configurable: true })
  t.after(() => Reflect.deleteProperty(globalThis, 'chrome'))
  assert.deepEqual(await collectOffer(canonical), product)
  runtime.sendMessage = async () => ({ data: { ...product, offerId: '872933703969' } })
  await assert.rejects(collectOffer(canonical), /不一致/)
  runtime.sendMessage = async () => ({ error: '商品标签页已关闭' })
  await assert.rejects(collectOffer(canonical), /商品标签页已关闭/)
})

/** 未安装扩展时给出本地安装目录。 */
test('缺少扩展时指出安装办法', async () => {
  await assert.rejects(collectOffer(canonical), /extensions\/1688-collector/)
})
