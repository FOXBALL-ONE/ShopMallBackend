import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'

const require = createRequire(import.meta.url)
const { parse, compileScript, compileTemplate } = require('vue/compiler-sfc')

function readProjectFile(path) {
  return readFileSync(new URL(`../${path}`, import.meta.url), 'utf8')
}

function assertCompilesAsVuePage(path) {
  const source = readProjectFile(path)
  const { descriptor, errors } = parse(source, { filename: path })
  assert.deepEqual(errors, [])
  const script = compileScript(descriptor, { id: path })
  const template = compileTemplate({
    filename: path,
    source: descriptor.template.content,
    id: path,
    compilerOptions: { bindingMetadata: script.bindings, expressionPlugins: ['typescript'] },
  })
  assert.deepEqual(template.errors, [])
  return source
}

test('purchase page compiles and shows return terms before add-to-cart', () => {
  const source = assertCompilesAsVuePage('app/pages/product/[id].vue')
  const disclosurePosition = source.indexOf('class="product-return-policy"')
  const purchasePosition = source.indexOf('class="product-add-button"')

  assert.ok(disclosurePosition >= 0)
  assert.ok(purchasePosition > disclosurePosition)
  assert.match(source, /to="\/shipping-returns"/)
  assert.match(source, /productDetail\.returnConditions/)
  assert.match(source, /productDetail\.returnIssues/)
})

test('order detail keeps its after-sales link tied to the current order', () => {
  const source = assertCompilesAsVuePage('app/pages/orders/[orderNo]/index.vue')
  const link = assertCompilesAsVuePage('app/components/CustomerOrderSupportLink.vue')

  assert.match(source, /class="order-after-sales"/)
  assert.match(source, /orderDetail\.afterSales\.(?:request|conditions|issues)/)
  assert.match(source, /<CustomerOrderSupportLink :order-no="order\.order_no">/)
  assert.match(source, /to="\/shipping-returns"/)
  assert.match(link, /path: '\/account\/support-tickets', query: \{ create: '1', order_no: orderNo \}/)
})

test('after-sales deep links open the order form and require a customer-owned order', () => {
  const support = assertCompilesAsVuePage('app/pages/account/support-tickets.vue')
  const service = readProjectFile('../src/main/kotlin/top/foxball/shopmall/service/impl/SupportTicketServiceImpl.kt')

  assert.match(support, /route\.query\.create/)
  assert.match(support, /route\.query\.order_no/)
  assert.match(support, /ticketForm\.serviceType = 'AFTER_SALES'/)
  assert.match(support, /ticketForm\.orderNo = orderNo/)
  assert.match(service, /findByOrderNoAndCustomerId\(it, customerId\)[\s\S]*?order\.customerId != customerId[\s\S]*?throw ForbiddenException/)
})

test('all storefront languages disclose the return window and item-condition terms', () => {
  const catalogMessages = readProjectFile('app/i18n/catalog-detail.ts')
  const locales = ['en-US', 'zh-CN', 'ru-RU'].map(locale => readProjectFile(`i18n/locales/${locale}/account.ts`))
  const allCopy = [catalogMessages, ...locales].join('\n')

  assert.match(allCopy, /30 days/)
  assert.match(allCopy, /30 天/)
  assert.match(allCopy, /30 дней/)
  assert.match(allCopy, /unworn/)
  assert.match(allCopy, /未穿着/)
  assert.match(allCopy, /неношеными/)
  assert.match(allCopy, /Final.sale/i)
  assert.match(allCopy, /最终销售/)
  assert.match(allCopy, /Final Sale/)
  assert.match(allCopy, /damaged, defective/)
  assert.match(allCopy, /破损、有瑕疵/)
  assert.match(allCopy, /повреждённый, бракованный/)
})
