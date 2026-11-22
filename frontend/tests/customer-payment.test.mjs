import assert from 'node:assert/strict'
import test from 'node:test'
import { customerCheckoutTarget, customerPaymentDeadline, customerQuoteMatches, shouldRequoteOrder } from '../app/utils/customer-payment.ts'

const order = { order_no: 'ORDER-1', currency: 'CNY', payment_provider: 'alipay' }
const now = Date.parse('2026-11-22T04:00:00Z')
const checkout = {
  ...order,
  status: 'PENDING_PAYMENT',
  expires_at: '2026-11-22T04:05:00Z',
  checkout_url: 'https://openapi.alipay.com/gateway.do?order=ORDER-1'
}

test('支付宝仅允许跳转至受支持的 HTTPS 网关', () => {
  assert.equal(customerCheckoutTarget(checkout, order, now), checkout.checkout_url)
  assert.equal(customerCheckoutTarget({
    ...checkout, checkout_url: 'https://openapi-sandbox.dl.alipaydev.com/gateway.do?order=ORDER-1'
  }, order, now), 'https://openapi-sandbox.dl.alipaydev.com/gateway.do?order=ORDER-1')
  assert.equal(customerCheckoutTarget({ ...checkout, checkout_url: 'https://example.com/gateway.do' }, order, now), null)
  assert.equal(customerCheckoutTarget({ ...checkout, checkout_url: 'https://openapi.alipay.com/other' }, order, now), null)
})

test('收银台响应必须匹配订单号、币种和支付渠道', () => {
  for (const mismatch of [{ order_no: 'ORDER-2' }, { currency: 'USD' }, { payment_provider: 'stripe' }, { expires_at: '2026-11-22T04:00:00Z' }]) {
    assert.equal(customerCheckoutTarget({ ...checkout, ...mismatch }, order, now), null)
  }
})

test('无偏移的报价到期时间使用 UTC；报价必须覆盖请求的 SKU 和数量', () => {
  const option = { currency: 'CNY', payment_provider: 'alipay' }
  const input = { currency: 'CNY', variant_ids: [11, 22], quantities: [2, 1] }
  const quote = {
    ...option, quote_id: 'quote', available_options: [option], total_amount: 25,
    expires_at: '2026-11-22T04:05:00', items: [
      { variant_id: 22, quantity: 1, unit_price: 5, line_total: 5 },
      { variant_id: 11, quantity: 2, unit_price: 10, line_total: 20 },
    ],
  }
  assert.equal(customerPaymentDeadline(quote.expires_at), Date.parse('2026-11-22T04:05:00Z'))
  assert.equal(customerQuoteMatches(quote, input, now), true)
  assert.equal(customerQuoteMatches(quote, { ...input, quantities: [1, 2] }, now), false)
  assert.equal(customerQuoteMatches(quote, { ...input, currency: 'USD' }, now), false)
  assert.equal(customerQuoteMatches(quote, input, now + 300_000), false)
})

test('仅在服务端明确拒绝报价时解除幂等重试锁', () => {
  assert.equal(shouldRequoteOrder(409, '结账报价已失效或不再适用，请刷新报价并重新确认'), true)
  assert.equal(shouldRequoteOrder(409, '上一次下单请求仍在处理中，请稍后重试'), false)
  assert.equal(shouldRequoteOrder(409, '幂等键已用于不同请求'), false)
  assert.equal(shouldRequoteOrder(409, 'Unknown conflict'), false)
})
