import assert from 'node:assert/strict'
import test from 'node:test'
import { orderPaymentMessages } from '../app/i18n/order-payment.ts'
import { classifyOrderSubmissionFailure, customerCheckoutTarget, customerPaymentDeadline, customerQuoteMatches } from '../app/utils/customer-payment.ts'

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

test('报价的时间使用 UTC，且每条商品必须包含 SKU、数量和规格', () => {
  const option = { currency: 'CNY', payment_provider: 'alipay' }
  const input = { currency: 'CNY', variant_ids: [11, 22], quantities: [2, 1] }
  const quote = {
    ...option, quote_id: 'quote', available_options: [option], total_amount: 25,
    expires_at: '2026-11-22T04:05:00', items: [
      { variant_id: 22, quantity: 1, unit_price: 5, line_total: 5, sku: 'SKU-22', color: 'BLACK', size: null, variant_attributes: [] },
      { variant_id: 11, quantity: 2, unit_price: 10, line_total: 20, sku: 'SKU-11', color: 'RED', size: 'M', variant_attributes: [] },
    ],
  }
  assert.equal(customerPaymentDeadline(quote.expires_at), Date.parse('2026-11-22T04:05:00Z'))
  assert.equal(customerQuoteMatches(quote, input, now), true)
  assert.equal(customerQuoteMatches({ ...quote, items: [{ ...quote.items[0], variant_attributes: undefined }, quote.items[1]] }, input, now), false)
  assert.equal(customerQuoteMatches(quote, { ...input, quantities: [1, 2] }, now), false)
  assert.equal(customerQuoteMatches(quote, { ...input, currency: 'USD' }, now), false)
  assert.equal(customerQuoteMatches(quote, input, now + 300_000), false)
})

test('下单恢复根据错误码判断，兼容旧响应并保守处理未知结果', () => {
  const classify = (status, fields = {}) => classifyOrderSubmissionFailure({
    status, message: 'Localised detail', retryAfterSeconds: null, transportFailure: false, ...fields,
  })
  assert.equal(classify(409, { error: 'ORDER_REQUEST_PROCESSING' }), 'processing')
  assert.equal(classify(409, { error: 'IDEMPOTENCY_KEY_MISMATCH', retryAfterSeconds: 1 }), 'conflict')
  assert.equal(classify(409, { error: 'CHECKOUT_QUOTE_INVALID' }), 'quote-invalid')
  assert.equal(classify(403, { error: 'ORDER_IDEMPOTENCY_KEY_INVALID' }), 'key-invalid')
  assert.equal(classify(429, { error: 'ORDER_WINDOW_LIMIT', retryAfterSeconds: 20 }), 'window-limit')
  assert.equal(classify(409, { message: '幂等键已用于不同请求' }), 'conflict')
  assert.equal(classify(409, { message: '结账报价已失效或不再适用，请刷新报价并重新确认' }), 'quote-invalid')
  assert.equal(classify(409, { retryAfterSeconds: 1 }), 'processing')
  assert.equal(classify(409, { message: '距上次下单不足 5 分钟，请稍后再试' }), 'window-limit')
  assert.equal(classify(403, { message: '幂等键无效或不属于当前用户' }), 'key-invalid')
  assert.equal(classify(403), 'rejected')
  assert.equal(classify(409, { message: '下单幂等键冲突，请重试查询原订单' }), 'unknown')
  assert.equal(classify(503, { error: 'IDEMPOTENCY_KEY_MISMATCH' }), 'unknown')
  assert.equal(classify(403, { error: 'ORDER_IDEMPOTENCY_KEY_INVALID', transportFailure: true }), 'unknown')
})

test('结账恢复提示覆盖顾客端三个语种', () => {
  assert.deepEqual(Object.keys(orderPaymentMessages).sort(), ['en-US', 'ru-RU', 'zh-CN'])
  for (const key of ['orderConflict', 'reviewNewQuote', 'orderProcessing', 'retryExisting', 'orderKeyInvalid', 'legacyOrderUnknown', 'viewOrders']) {
    const labels = Object.values(orderPaymentMessages).map(locale => locale.customerPayment[key])
    assert.ok(labels.every(label => typeof label === 'string' && label.trim()), key)
    assert.equal(new Set(labels).size, labels.length, key)
  }
})
