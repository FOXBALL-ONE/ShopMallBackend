import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import vm from 'node:vm'

const root = new URL('../../', import.meta.url)
const require = createRequire(import.meta.url)
const vue = require('vue')
const { compileScript, parse } = require('vue/compiler-sfc')
const ts = require('typescript')

function evaluate(source, filename, globals, imports) {
  const { outputText } = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  })
  const exports = {}
  vm.runInNewContext(outputText, {
    ...globals,
    exports,
    require(path) {
      assert.ok(path in imports, `Unexpected import ${path}`)
      return imports[path]
    },
  }, { filename })
  return exports
}

const imageUtility = 'back/app/utils/catalog-images.ts'
const { catalogImages } = evaluate(readFileSync(new URL(imageUtility, root), 'utf8'), imageUtility, {}, {})

async function homeSlides(app, sections) {
  const filename = `${app}/app/pages/index.vue`
  const { descriptor, errors } = parse(readFileSync(new URL(filename, root), 'utf8'), { filename })
  assert.deepEqual(errors, [])
  const script = compileScript(descriptor, { id: filename }).content.replaceAll('import.meta.client', 'false')
  const context = {
    useAsyncData: async (_key, load) => ({ data: vue.ref(await load()) }),
    useCatalogCategories: async () => ({ data: vue.ref([]) }),
    useHomeRecommendationApi: () => ({ current: async () => ({ sections }) }),
    useRouter: () => ({}),
    useCustomerSession: () => ({ userId: vue.ref(null) }),
    useCustomerCart: () => ({}),
    useAnnouncementCenter: () => ({}),
    useStorefrontI18n: () => ({ t: key => key }),
    useStorefrontRegion: () => ({}),
    useHead() {},
  }
  const imports = {
    vue: {
      ...vue,
      withAsyncContext: callback => [callback(), () => {}],
      onBeforeUnmount() {},
      onMounted() {},
    },
    '~/components/home/HomeRecommendationSection.vue': { __esModule: true, default: {} },
    '~/utils/catalog-images': { catalogImages },
  }
  const page = evaluate(script, filename, context, imports).default
  const state = await page.setup({}, { expose() {} })
  return Array.from(state.heroSlides.value)
}

function product(id, images = [`/products/${id}.jpg`]) {
  return {
    id,
    images,
    name: `Product ${id}`,
    description: '',
    highlight: [],
  }
}

function section(code, products) {
  return { code, groups: [{ products }] }
}

for (const app of ['frontend', 'back']) {
  test(`${app} shows all eight configured slides in manual order`, async () => {
    const featured = Array.from({ length: 8 }, (_, index) => product(index + 1))
    const slides = await homeSlides(app, [section('hero_carousel', featured), section('other', [product(9)])])

    assert.deepEqual(slides.map(slide => slide.to), featured.map(item => `/product/${item.id}`))
  })

  test(`${app} uses other sections when all configured slides lack usable images`, async () => {
    const displayable = {
      ...product(3, [' ', '/products/3.jpg']),
      image_details: [
        { url: ' ', is_primary: true },
        { url: '/products/3.jpg', is_primary: false, alt_text: 'Product photo' },
      ],
      image_positions: ['center', 'top'],
    }
    const slides = await homeSlides(app, [
      section('hero_carousel', [product(1, []), product(2, [' '])]),
      section('other', [displayable, displayable]),
    ])

    assert.equal(slides.length, 1)
    assert.equal(slides[0].to, '/product/3')
    assert.equal(slides[0].image, '/products/3.jpg')
    assert.equal(slides[0].position, 'top')
    if (app === 'back') assert.equal(slides[0].alt, 'Product photo')
  })
}
