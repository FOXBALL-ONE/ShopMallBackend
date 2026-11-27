const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const vm = require('node:vm')
const ts = require('typescript')
const vue = require('vue')
const { test } = require('node:test')

function loadShippingPolicyModule() {
  const source = fs.readFileSync(path.resolve(__dirname, '../app/composables/useShippingPolicy.ts'), 'utf8')
  const compiled = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText
  const module = { exports: {} }
  vm.runInNewContext(compiled, {
    module,
    exports: module.exports,
    require: id => id === 'vue' ? vue : require(id),
  })
  return module.exports
}

const {
  isShippingDestinationEligible,
  normalizeShippingPolicy,
  normalizeShippingPolicyResponse,
  shippingPolicyForDestination,
} = loadShippingPolicyModule()

const configuredPolicy = {
  country_code: 'US',
  currency: 'USD',
  method: 'standard',
  fee: 6,
  free_shipping_threshold: 79,
  min_business_days: 3,
  max_business_days: 5,
}

test('an unavailable or null policy fails closed for destination eligibility', () => {
  assert.equal(isShippingDestinationEligible(null, 'US'), false)
  assert.equal(isShippingDestinationEligible(undefined, 'US'), false)
  assert.equal(isShippingDestinationEligible(normalizeShippingPolicy({
    ...configuredPolicy,
    country_code: '',
  }), 'US'), false)
})

test('a configured destination is distinct from an unsupported destination', () => {
  const policy = normalizeShippingPolicy(configuredPolicy)

  assert.ok(policy)
  assert.equal(isShippingDestinationEligible(policy, 'us'), true)
  assert.equal(isShippingDestinationEligible(policy, 'CA'), false)
})

test('a missing destination policy stays distinct from an unsupported destination', () => {
  const response = normalizeShippingPolicyResponse({
    eligible_destinations: [],
    missing_destinations: ['US'],
    policies: {},
  })

  assert.ok(response)
  assert.deepEqual([...response.missing_destinations], ['US'])
  assert.equal(shippingPolicyForDestination(response.policies, 'US'), null)
  assert.equal(isShippingDestinationEligible(null, 'US'), false)
})

test('an explicitly empty policy response is missing configuration, while an unavailable response is invalid', () => {
  const empty = normalizeShippingPolicyResponse({
    eligible_destinations: [],
    missing_destinations: [],
    policies: {},
  })

  assert.ok(empty)
  assert.deepEqual([...empty.eligible_destinations], [])
  assert.deepEqual([...empty.missing_destinations], [])
  assert.deepEqual(Object.keys(empty.policies), [])
  assert.equal(normalizeShippingPolicyResponse(null), null)
  assert.equal(isShippingDestinationEligible(null, 'CA'), false)
})

test('a configured policy distinguishes an unsupported market from a missing one', () => {
  const response = normalizeShippingPolicyResponse({
    eligible_destinations: ['US'],
    missing_destinations: ['CA'],
    policies: { US: configuredPolicy },
  })

  assert.ok(response)
  assert.ok(shippingPolicyForDestination(response.policies, 'US'))
  assert.equal(shippingPolicyForDestination(response.policies, 'CA'), null)
})
