import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import vm from 'node:vm'
import ts from 'typescript'
import * as vue from 'vue'

const require = createRequire(import.meta.url)
const { parse, compileScript, compileTemplate } = require('vue/compiler-sfc')
const apiBase = 'https://shop.example.test/api'

function setup(storefront, file, exposed, fetch) {
  const directory = new URL(`../../${storefront}/`, import.meta.url)
  const requireFromApp = createRequire(new URL('package.json', directory))
  const { createFetch } = createRequire(requireFromApp.resolve('nuxt/package.json'))('ofetch')
  const fetchFactory = options => createFetch({ ...options, fetch })
  const redirect = []
  const mounted = []
  const session = { userId: vue.ref(7), requireSignIn: async () => 7, rememberUserId() {} }
  const locales = ['en-US', 'zh-CN', 'ru-RU']
  const localeHelpers = {
    isStorefrontLocale: value => locales.includes(value),
    normalizeStorefrontLocale: value => locales.includes(value) ? value : 'en-US',
    STOREFRONT_LOCALE_OPTIONS: locales.map(code => ({ code, label: code })),
    useStorefrontI18n: () => ({
      t: key => ({
        'auth.register.validation.usernameNoAt': 'Username cannot contain @.',
        'auth.register.validation.emailLength': 'Email address may contain at most 100 characters.',
      })[key] ?? key,
      currentLocale: vue.ref('en-US'),
      setStorefrontLocale: async () => {},
    }),
  }
  const imports = {
    vue: { ...vue, onMounted: callback => mounted.push(callback), onBeforeUnmount() {} },
    ofetch: { createFetch: fetchFactory },
    '~/composables/useStorefrontI18n': localeHelpers,
  }
  const globals = {
    ...localeHelpers,
    computed: vue.computed,
    definePageMeta() {}, useHead() {},
    setInterval: () => 1, clearInterval() {},
    useCookie: () => vue.ref(null),
    useCustomerSession: () => session,
    useToast: () => ({ add() {} }),
    useRoute: () => ({ query: {} }),
    useRouter: () => ({ replace: async path => redirect.push(path) }),
    useRuntimeConfig: () => ({ public: { apiBase } }),
    useStorefrontApiBase: () => apiBase,
    createError: detail => Object.assign(new Error(detail.statusMessage), detail),
    $fetch: { create: defaults => fetchFactory({ defaults }) },
    Headers, URL, URLSearchParams,
  }
  const app = new URL('app/', directory)
  function load(path, source = readFileSync(new URL(path, app), 'utf8')) {
    const module = { exports: {} }
    const output = ts.transpileModule(source.replaceAll('import.meta.client', 'false').replaceAll('import.meta.server', 'true'), {
      compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
    }).outputText
    vm.runInNewContext(output, {
      ...globals, module, exports: module.exports,
      require: id => imports[id] ?? (id.startsWith('~/') ? load(`${id.slice(2)}.ts`) : require(id)),
    }, { filename: path })
    return module.exports
  }
  globals.useHttp = load('composables/useHttp.ts').useHttp
  globals.useCustomerAuthApi = load('composables/useCustomerAuthApi.ts').useCustomerAuthApi

  const source = readFileSync(new URL(file, app), 'utf8').replace('</script>', `\ndefineExpose({ ${exposed} })\n</script>`)
  const { descriptor, errors } = parse(source, { filename: file })
  assert.deepEqual(errors, [])
  const script = compileScript(descriptor, { id: file })
  assert.deepEqual(compileTemplate({
    filename: file,
    source: descriptor.template.content,
    id: file,
    compilerOptions: { bindingMetadata: script.bindings, expressionPlugins: ['typescript'] },
  }).errors, [])
  let page
  const scope = vue.effectScope()
  scope.run(() => load(file, script.content).default.setup({}, { expose: value => { page = value } }))
  return { page, redirect, mount: () => mounted.forEach(callback => callback()), stop: () => scope.stop() }
}

const response = data => Response.json({ status: 200, data })

for (const [file, formCount] of [['pages/login.vue', 2], ['pages/register.vue', 1]]) {
  test(`${file} enables credential submission only after mounting and has no native GET fallback`, t => {
    const { page, mount, stop } = setup('frontend', file, 'formReady', () => assert.fail('unexpected request'))
    t.after(stop)
    const template = readFileSync(new URL(`../app/${file}`, import.meta.url), 'utf8')
    const forms = [...template.matchAll(/<form\b([^>]+)>([\s\S]*?)<\/form>/g)]
    assert.equal(forms.length, formCount)
    for (const [, attributes, content] of forms) {
      assert.match(attributes, /method="post"/)
      assert.match(attributes, /:inert="!formReady"/)
      assert.match(content, /type="submit"\s+:disabled="!formReady \|\| isSubmitting"/)
    }
    assert.equal(page.formReady.value, false)
    mount()
    assert.equal(page.formReady.value, true)
  })
}
const phone = `+1${'202'}${'5550147'}`

for (const storefront of ['frontend', 'back']) {
  test(`${storefront} applies the same email length limit to sending a code and registering`, async t => {
    const requests = []
    const state = storefront === 'frontend' ? 'registerForm' : 'form'
    const { page, stop } = setup(storefront, 'pages/register.vue',
      `${state}, formError, sendVerificationCode, submitRegistration`, async (url, options) => {
        requests.push({ path: new URL(url).pathname, form: Object.fromEntries(new URLSearchParams(options.body)) })
        return Response.json({ status: 200, message: 'Code sent' })
      })
    t.after(stop)
    const boundary = `${'a'.repeat(60)}@${'b'.repeat(34)}.test`

    page[state].email = `a${boundary}`
    await page.sendVerificationCode()
    assert.match(page.formError.value, /at most 100 characters/)
    await page.submitRegistration()
    assert.match(page.formError.value, /at most 100 characters/)
    assert.deepEqual(requests, [])

    page[state].email = ` ${boundary} `
    await page.sendVerificationCode()
    assert.equal(page.formError.value, '')
    assert.deepEqual(requests, [{ path: '/api/auth/verification-code', form: { email: boundary } }])
  })

  test(`${storefront} serializes edited empty profile fields and omits surviving settings`, async t => {
    const updates = []
    const stored = {
      id: 7, first_name: 'Ada', last_name: 'Customer', phone, avatar: 'https://images.example.test/avatar.png',
      birthday: '2000-01-31', locale: null, currency: null, marketing_consent: true, bust: 90,
    }
    const { page, stop } = setup(storefront, 'pages/account/profile.vue', 'loadProfilePage, saveProfile, profile, profileForm, profileError', async (url, options) => {
      const request = new URL(url)
      if (request.pathname.endsWith('/delivery-addresses')) return response({ list: [] })
      if (options.method === 'GET') return response(stored)
      updates.push(Object.fromEntries(request.searchParams))
      for (const field of ['phone', 'avatar', 'birthday']) {
        if (request.searchParams.has(field)) stored[field] = request.searchParams.get(field) || null
      }
      const { bust, ...profileUpdate } = stored
      return response(profileUpdate)
    })
    t.after(stop)
    await page.loadProfilePage()
    assert.equal(page.profileForm.phone, phone, page.profileError.value)

    page.profileForm.phone = ' '
    await page.saveProfile()
    assert.equal(page.profileError.value, '')
    assert.deepEqual(updates[0], { phone: '' })
    assert.equal(page.profile.value.phone, null)
    assert.equal(page.profile.value.birthday, '2000-01-31')
    assert.equal(page.profile.value.bust, 90)

    await page.loadProfilePage()
    page.profileForm.avatar = ''
    page.profileForm.birthday = ''
    await page.saveProfile()
    assert.deepEqual(updates[1], { avatar: '', birthday: '' })
    await page.loadProfilePage()
    assert.deepEqual(['phone', 'avatar', 'birthday'].map(field => page.profileForm[field]), ['', '', ''])
    assert.deepEqual([page.profile.value.locale, page.profile.value.currency, page.profile.value.marketing_consent], [null, null, true])
  })

  test(`${storefront} rejects at signs in registration usernames and signs in with the registered email`, async t => {
    const requests = []
    const registeredEmail = 'customer@example.test'
    const state = storefront === 'frontend' ? 'registerForm' : 'form'
    const { page, redirect, stop } = setup(storefront, 'pages/register.vue', `${state}, formError, submitRegistration`, async (url, options) => {
      const path = new URL(url).pathname
      requests.push({ path, form: Object.fromEntries(new URLSearchParams(options.body)) })
      return path === '/api/users/Register'
        ? response({ email: registeredEmail })
        : response({ user_id: 7, user_info: { first_name: 'Ada', username: 'customer' } })
    })
    t.after(stop)
    Object.assign(page[state], {
      email: 'Customer@example.test', username: 'legacy@customer', password: 'test-password',
      confirmPassword: 'test-password', verificationCode: '123456', acceptedTerms: true,
    })
    await page.submitRegistration()
    assert.match(page.formError.value, /username cannot contain.*@/i)
    assert.deepEqual(requests, [])

    page[state].username = 'customer'
    await page.submitRegistration()
    assert.equal(page.formError.value, '')
    assert.deepEqual(requests.map(({ path }) => path), ['/api/users/Register', '/api/auth/login'])
    assert.equal(requests[0].form.username, 'customer')
    assert.equal(requests[1].form.identifier, registeredEmail)
    assert.equal(redirect.length, 1)
  })
}
