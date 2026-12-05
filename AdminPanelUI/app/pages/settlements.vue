<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'

interface Batch {
  id: string
  imported_by: number
  imported_at: string
  line_count: number
  totals: {
    currency: string
    local_receipts: string
    local_refunds: string
    local_net: string
    channel_receipts: string
    channel_refunds: string
    fees: string
    net: string
  }[]
  difference_count: number
}
interface Line {
  id: number
  kind: string
  order_no: string | null
  payment_ref: string
  refund_ref: string
  local_currency: string | null
  local_gross: string | null
  channel_currency: string | null
  channel_gross: string | null
  fee: string | null
  net: string | null
  difference: string
  resolution: string | null
  resolved_by: number | null
  resolved_at: string | null
}

const header = 'day,kind,payment_ref,refund_ref,currency,gross,fee,net'
const descriptions: Record<string, string> = {
  LOCAL_ONLY: '仅本地有记录', CHANNEL_ONLY: '仅渠道有记录', LOCAL_UNVERIFIED: '本地凭证不完整',
  AMOUNT: '金额不同', CURRENCY: '币种不同', NET: '渠道净额与总额扣费后不符',
}
const { get, post } = useHttp(String(useRuntimeConfig().public.adminApiBase || 'http://127.0.0.1:8080/admin/api'))
const provider = ref('stripe')
const day = ref(new Date().toISOString().slice(0, 10))
const statement = ref('')
const batches = ref<Batch[]>([])
const batchId = ref('')
const lines = ref<Line[]>([])
const outstanding = ref<number>()
const page = ref(0)
const differencesOnly = ref(false)
const busy = ref(false)
const error = ref('')
const editing = ref<number>()
const reason = ref('')
const active = computed(() => batches.value.find(b => b.id === batchId.value))
const pages = computed(() => Math.ceil((differencesOnly.value ? active.value?.difference_count || 0 : active.value?.line_count || 0) / 50))

async function operate(action: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try { await action() }
  catch (e) { error.value = e instanceof Error ? e.message : '操作失败，请重试' }
  finally { busy.value = false }
}

async function loadLines() {
  editing.value = undefined
  reason.value = ''
  lines.value = []
  outstanding.value = undefined
  if (batchId.value) {
    const result = await get<{ lines: Line[], outstanding: number }>(`/settlements/${batchId.value}`,
      { page: page.value, differences_only: differencesOnly.value })
    lines.value = result.lines
    outstanding.value = result.outstanding
  }
}

async function history(preferred?: string) {
  batches.value = []
  batchId.value = ''
  lines.value = []
  page.value = 0
  if (!day.value) throw new Error('请选择有效账日')
  batches.value = (await get<{ batches: Batch[] }>('/settlements', { provider: provider.value, day: day.value })).batches
  batchId.value = preferred || batches.value[0]?.id || ''
  await loadLines()
}

function importStatement() {
  return operate(async () => {
    if (!day.value || !statement.value.trim()) throw new Error('请选择账日并提供含表头的 CSV')
    const form = new FormData()
    form.set('provider', provider.value)
    form.set('day', day.value)
    form.set('statement', statement.value)
    const result = await post<{ batch_id: string }, FormData>('/settlements', form, { payloadMode: 'json' })
    await history(result.batch_id)
  })
}

async function readFile(event: Event) {
  const file = (event.target as HTMLInputElement).files?.[0]
  if (!file) return
  await operate(async () => {
    if (file.size > 1000003) throw new Error('CSV 文件最多 1 MB')
    statement.value = await file.text()
  })
}

function resolveLine(line: Line) {
  return operate(async () => {
    const note = reason.value.trim()
    if (note.length < 5 || note.length > 300) throw new Error('处置说明须为 5 至 300 个字符')
    const form = new FormData()
    form.set('reason', note)
    await post(`/settlements/lines/${line.id}/resolve`, form, { payloadMode: 'json' })
    await loadLines()
  })
}
onMounted(() => operate(() => history()))
</script>

<template>
  <main class="settlement">
    <h1>账期日结</h1>
    <fieldset :disabled="busy">
      <legend>渠道与账期</legend>
      <div class="controls">
        <label>渠道
          <select v-model="provider" @change="statement = ''; operate(() => history())">
            <option value="stripe">Stripe</option><option value="alipay">支付宝</option>
          </select>
        </label>
        <label>UTC 账日 <input v-model="day" type="date" @change="statement = ''; operate(() => history())"></label>
        <button type="button" @click="operate(() => history())">刷新历史</button>
      </div>
      <small>按所选 UTC 日期 00:00 至次日 00:00 核对。本地收款按支付时间，退款按确认流水入账时间。</small>
    </fieldset>
    <details>
      <summary>导入脱敏渠道账单</summary>
      <fieldset :disabled="busy">
        <label>选择 CSV <input type="file" accept=".csv,text/csv" @change="readFile"></label>
        <small>UTF-8 文件，最多 1 MB、5000 条明细。仅提供交易字段，请移除姓名、邮箱等个人资料。</small>
        <label>账单内容
          <textarea v-model="statement" :placeholder="header" rows="5" maxlength="1000000" />
        </label>
        <small>表头须为 <code>{{ header }}</code>。无交易的账日只填表头。</small>
        <small>每行按表头顺序填写 UTC 账日。收款用 PAYMENT（正数），退款用 REFUND（负数），渠道确认的退款冲正用 REVERSAL（正数）。payment_ref 填 {{ provider === 'stripe' ? 'PaymentIntent ID' : '支付宝交易号 trade_no' }}，退款和冲正行另填原{{ provider === 'stripe' ? '退款 ID' : '商户退款号 out_request_no' }}。编号限 1–128 位字母、数字、下划线或连字符。</small>
        <small>日期用 YYYY-MM-DD，币种用三位大写字母。金额以主币单位填写，最多两位小数。收款为正，退款为负，扣费为正，退费为负，净额为总额减手续费。手续费取自渠道账单。</small>
        <button type="button" @click="importStatement">生成日结结果</button>
      </fieldset>
    </details>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-if="busy" role="status">正在处理…</p>
    <fieldset v-if="batches.length" :disabled="busy">
      <legend>日结结果</legend>
      <div class="controls">
        <label>历史批次
          <select v-model="batchId" @change="page = 0; operate(loadLines)">
            <option v-for="b in batches" :key="b.id" :value="b.id">{{ b.imported_at }} UTC · 操作人 {{ b.imported_by }} · {{ b.id.slice(0, 8) }}</option>
          </select>
        </label>
        <label><input v-model="differencesOnly" type="checkbox" @change="page = 0; operate(loadLines)"> 只看差异</label>
      </div>
      <p>{{ active?.line_count }} 条交易，{{ active?.difference_count }} 条存在差异<span v-if="outstanding !== undefined">，{{ outstanding }} 条未处置 · {{ outstanding === 0 ? '已结清' : '待处置' }}</span></p>
      <div v-if="active?.totals.length" class="scroll">
        <table>
          <caption>全账期汇总</caption>
          <thead><tr><th>币种</th><th>本地收款</th><th>本地退款</th><th>本地净收付（扣费前）</th><th>渠道收款</th><th>渠道退款</th><th>渠道手续费</th><th>渠道净额</th></tr></thead>
          <tbody><tr v-for="total in active.totals" :key="total.currency">
            <th>{{ total.currency }}</th><td>{{ total.local_receipts }}</td><td>{{ total.local_refunds }}</td><td>{{ total.local_net }}</td>
            <td>{{ total.channel_receipts }}</td><td>{{ total.channel_refunds }}</td><td>{{ total.fees }}</td><td>{{ total.net }}</td>
          </tr></tbody>
        </table>
      </div>
      <div class="scroll">
        <table>
          <thead><tr><th>交易 / 订单</th><th>本地总额</th><th>渠道总额</th><th>手续费</th><th>净额</th><th>核对及处置</th></tr></thead>
          <tbody>
            <tr v-for="line in lines" :key="line.id">
              <td>{{ line.kind === 'PAYMENT' ? '收款' : '退款' }} {{ line.order_no }}
                <small>{{ line.payment_ref }}</small><small v-if="line.refund_ref">{{ line.refund_ref }}</small></td>
              <td>{{ line.local_currency }} {{ line.local_gross ?? '—' }}</td>
              <td>{{ line.channel_currency }} {{ line.channel_gross ?? '—' }}</td>
              <td>{{ line.channel_currency }} {{ line.fee ?? '—' }}</td><td>{{ line.channel_currency }} {{ line.net ?? '—' }}</td>
              <td>{{ line.difference ? line.difference.split(',').map(code => descriptions[code]).join('、') : '一致' }}
                <small v-if="line.resolution">{{ line.resolution }} · 操作人 {{ line.resolved_by }} · {{ line.resolved_at }} UTC</small>
                <template v-else-if="line.difference">
                  <button v-if="editing !== line.id" @click="editing = line.id; reason = ''">登记处置</button>
                  <template v-else>
                    <label>核对依据及处理结果 <textarea v-model="reason" maxlength="300" /></label>
                    <small>填写 5 至 300 个字符，保存后可追溯。</small>
                    <button @click="resolveLine(line)">保存记录</button>
                    <button @click="editing = undefined">取消</button>
                  </template>
                </template>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-if="!busy && !lines.length">没有符合条件的明细。</p>
      <div v-if="pages > 1" class="controls">
        <button :disabled="page === 0" @click="page--; operate(loadLines)">上一页</button>
        {{ page + 1 }} / {{ pages }}
        <button :disabled="page + 1 >= pages" @click="page++; operate(loadLines)">下一页</button>
      </div>
    </fieldset>
    <p v-else-if="!busy && !error">所选渠道和账日暂无日结记录。</p>
  </main>
</template>

<style scoped>
.settlement { display: grid; gap: 1rem; min-width: 0; }
h1 { margin: 0; font-size: 1.6rem; }
fieldset, details { min-width: 0; border: 1px solid #d1d5db; border-radius: 6px; padding: 1rem; }
details fieldset { border: 0; padding: 1rem 0 0; }
summary, button { cursor: pointer; }
.controls { display: flex; flex-wrap: wrap; align-items: center; gap: .8rem; }
label, small { display: block; }
small { margin: .3rem 0; color: #526172; overflow-wrap: anywhere; }
input, select, textarea, button { font: inherit; }
button { padding: .25rem .65rem; }
textarea { display: block; width: 100%; box-sizing: border-box; }
.scroll { overflow-x: auto; }
table { width: 100%; border-collapse: collapse; }
th, td { text-align: left; padding: .6rem; border-bottom: 1px solid #ddd; vertical-align: top; }
[role=alert] { color: #a52626; }
</style>
