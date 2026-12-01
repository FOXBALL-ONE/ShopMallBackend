import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import vm from 'node:vm'
import ts from 'typescript'
import * as vue from 'vue'
import { customerRequestDetails } from '../app/composables/useCustomerAccountApi.ts'

const require = createRequire(import.meta.url)
const { parse, compileScript, compileTemplate } = require('vue/compiler-sfc')
const { renderToString } = require('vue/server-renderer')

export const customerSupportTicketPages = ['pages/account/support-tickets.vue', '../../back/app/pages/account/support-tickets.vue']

export function setupCustomerSupportTicketPage(file, overrides = {}) {
  const appDirectory = new URL(file.startsWith('pages/') ? '../app/' : '../../back/app/', import.meta.url)
  const mounted = []
  const userId = vue.ref(overrides.userId ?? 7)
  const accessToken = vue.ref(overrides.accessToken ?? 'test-token')
  const ticketApi = {
    listTickets: async () => ({ list: [], pagination: { count: 1 } }),
    getOptions: async () => ({ service_types: [], priorities: [], default_priority: 'LOW', idempotency_ttl_seconds: 900 }),
    ...overrides.ticketApi,
  }
  const accountApi = {
    getProfile: async id => ({ id }),
    getOrders: async () => ({ list: [], pagination: { count: 1 } }),
    ...overrides.accountApi,
  }
  const i18n = { currentLocale: vue.ref('en-US'), formatDate: String, t: key => key }
  const globals = {
    definePageMeta() {}, useHead() {},
    useCustomerSession: () => ({
      userId,
      accessToken,
      isAuthenticated: vue.computed(() => !!userId.value && !!accessToken.value),
      requireSignIn: overrides.requireSignIn ?? (async () => accessToken.value ? userId.value : null),
      clear: () => { accessToken.value = null }
    }),
    useStorefrontI18n: () => i18n,
    useRoute: () => ({ path: file, query: overrides.query ?? {} }),
    useRouter: () => ({ replace: async () => {} }),
    useToast: () => ({ add() {} }),
    window: { confirm: () => true, matchMedia: () => ({ matches: false }), scrollTo() {}, ...overrides.window },
    setTimeout, clearTimeout, URL, URLSearchParams, FormData, AbortController, Blob, atob, crypto, Date, TextEncoder,
    ...overrides.globals,
  }
  const imports = {
    vue: { ...vue, onMounted: fn => mounted.push(fn) },
    '~/composables/useCustomerAccountApi': {
      useCustomerAccountApi: () => accountApi, customerRequestDetails,
    },
    '~/composables/useSupportTicketApi': { useSupportTicketApi: () => ticketApi },
    '~/composables/useStorefrontI18n': { useStorefrontI18n: () => i18n },
  }
  if (overrides.fetch) {
    const { createFetch } = createRequire(require.resolve('nuxt/package.json'))('ofetch')
    const create = options => createFetch({ ...options, fetch: overrides.fetch })
    imports.ofetch = { createFetch: create }
    globals.$fetch ??= create()
  }
  function load(path, source = readFileSync(new URL(path, appDirectory), 'utf8')) {
    const module = { exports: {} }
    const output = ts.transpileModule(source.replaceAll('import.meta.client', 'true').replaceAll('import.meta.server', 'false'), {
      compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
    }).outputText
    vm.runInNewContext(output, {
      ...globals, module, exports: module.exports,
      require: specifier => imports[specifier] ?? (specifier.startsWith('~/') ? load(`${specifier.slice(2)}.ts`) : require(specifier)),
    }, { filename: path })
    return module.exports
  }
  const source = readFileSync(new URL(`../app/${file}`, import.meta.url), 'utf8')
    .replace('</script>', `
      defineExpose({
        openTicket, loadDetail, loadEarlierMessages, ticketDetail, selectedTicketId, canLoadEarlierMessages,
        detailError, requestError, attachmentError, isLoadingEarlierMessages, detailPanel, refreshSupport, tickets, page, changePage, setFilter,
        createTicket, createReview, openCreateForm, closeCreateForm, ticketForm, createError, retrySeconds, messageDraft, messageFiles,
        onMessageFilesChange, messageError, sendMessage, closeTicket, orderSearch, searchOrder, availableOrderOptions,
        loadMoreOrders, hasMoreOrders, isCreateFormOpen, downloadAttachment, downloadingAttachmentIds
      })
    </script>`)
  const { descriptor, errors } = parse(source, { filename: file })
  assert.deepEqual(errors, [])
  const script = compileScript(descriptor, { id: file })
  const template = compileTemplate({
    filename: file, source: descriptor.template.content, id: file,
    compilerOptions: { bindingMetadata: script.bindings, expressionPlugins: ['typescript'] },
  })
  assert.deepEqual(template.errors, [])
  const scope = vue.effectScope()
  let page
  const bindings = scope.run(() => load(file, script.content).default.setup({}, { expose: value => { page = value } }))
  async function renderPage() {
    const { render } = load(file, template.code)
    const app = vue.createSSRApp({ setup: () => () => render({}, [], {}, vue.proxyRefs(bindings)) })
    app.component('CustomerAccountShell', (_, { slots }) => vue.h('main', slots.default()))
    app.component('UIcon', () => null)
    return renderToString(app)
  }
  return { page, userId, accessToken, load, renderPage, mount: () => Promise.all(mounted.map(fn => fn())), stop: () => scope.stop() }
}
