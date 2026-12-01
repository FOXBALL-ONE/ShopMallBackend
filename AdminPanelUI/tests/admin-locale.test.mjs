import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import vm from 'node:vm'
import { renderToString } from 'vue/server-renderer'

const require = createRequire(import.meta.url)
const { compileScript, parse } = require('vue/compiler-sfc')
const { createSSRApp, h } = require('vue')
const { NConfigProvider, NDatePicker, NEmpty, NInput, NPagination, NTime } = require('naive-ui')
const { setup: setupSsrStyles } = createRequire(require.resolve('naive-ui'))('@css-render/vue3-ssr')
const ts = require('typescript')

test('admin pages inherit Chinese component text and calendar formatting from the application root', async () => {
  const filename = 'app.vue'
  const { descriptor } = parse(readFileSync(new URL('../app/app.vue', import.meta.url), 'utf8'), { filename })
  const script = compileScript(descriptor, { id: filename, inlineTemplate: true })
  const code = ts.transpileModule(script.content, { compilerOptions: { module: ts.ModuleKind.CommonJS } }).outputText
  const exports = {}
  vm.runInNewContext(code, { require, exports }, { filename })
  const app = createSSRApp(exports.default)
  setupSsrStyles(app)
  app.component('NuxtLayout', { setup: (_, { slots }) => () => h(NConfigProvider, null, slots) })
  app.component('NuxtPage', {
    render: () => h('main', [
      h(NInput), h(NEmpty), h(NDatePicker),
      h(NPagination, { showSizePicker: true, pageSize: 25, pageSizes: [25] }),
      h(NTime, { time: new Date(2026, 0, 1), format: 'EEEE' }),
    ]),
  })
  const html = await renderToString(app)
  for (const label of ['请输入', '无数据', '选择日期', '25 / 页', '星期四']) {
    assert.ok(html.includes(label), `missing translated output: ${label}`)
  }
})
