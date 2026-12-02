import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createHash } from 'node:crypto'
import test from 'node:test'
import { collectOfferFile, parseOfferLink } from '../src/api/offerLink.js'

const offerId = '1071583053634'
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
    'file:///offer/1071583053634.html',
    '非链接',
  ]) {
    assert.throws(() => parseOfferLink(value), /1688 商品详情链接/)
  }
})

/** 验证工作台调用仓库内的扩展，返回文件完整保留题目样本所有字段。 */
test('链接导入保留完整 JSON 快照', async t => {
  const product = JSON.parse(readFileSync(new URL('../../samples/input/1071583053634.json', import.meta.url)))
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
  const file = await collectOfferFile(canonical)
  assert.deepEqual(JSON.parse(await file.text()), product)
  runtime.sendMessage = async () => ({ data: { ...product, offerId: '872933703969' } })
  await assert.rejects(collectOfferFile(canonical), /不一致/)
  runtime.sendMessage = async () => ({ error: '商品标签页已关闭' })
  await assert.rejects(collectOfferFile(canonical), /商品标签页已关闭/)
})

/** 未安装扩展时给出本地安装目录。 */
test('缺少扩展时指出安装办法', async () => {
  await assert.rejects(collectOfferFile(canonical), /extensions\/1688-collector/)
})
