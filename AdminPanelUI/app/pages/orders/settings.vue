<script setup lang="ts">
import { RefreshCw, Save } from '@lucide/vue'
import { useMessage } from 'naive-ui'
import { computed, onMounted, ref } from 'vue'
import { useOrderSettingsApi } from '~/composables/useOrderSettingsApi'
import type { OrderSettings } from '~/types/order-settings'

definePageMeta({ layout: 'default' })

const daysRule = '请输入 1–365 之间的整数（天），仅使用半角数字。'
const api = useOrderSettingsApi()
const message = useMessage()
const settings = ref<OrderSettings | null>(null)
const draftDays = ref('')
const loading = ref(false)
const saving = ref(false)
const loadError = ref('')
const attemptedSave = ref(false)
const conflict = ref<'refresh' | 'review' | null>(null)

const days = computed(() => {
  const value = Number(draftDays.value)
  return !/\D/.test(draftDays.value) && value >= 1 && value <= 365 ? value : null
})
const validationFeedback = computed(() => attemptedSave.value && days.value === null ? daysRule : undefined)
const busy = computed(() => loading.value || saving.value)
const hasChanges = computed(() => settings.value !== null && days.value !== settings.value.auto_receipt_days)
const canSave = computed(() => hasChanges.value && !busy.value && !loadError.value && conflict.value !== 'refresh')

function requestErrorHint(status?: number) {
  if (status === 401) return '请重新登录后再试。'
  if (status === 403) return '请核对当前账号的管理员权限。'
  if (status === 429) return '请求过于频繁，请稍后重试。'
  return '请稍后重试。'
}

async function loadSettings() {
  if (busy.value) return
  const previous = settings.value
  const keepDraft = conflict.value !== null || (previous !== null && draftDays.value !== String(previous.auto_receipt_days))

  loading.value = true
  loadError.value = ''
  try {
    const latest = await api.getSettings()
    settings.value = latest
    if (!keepDraft) draftDays.value = String(latest.auto_receipt_days)
    const settingsChanged = latest.settings_id !== previous?.settings_id || latest.version !== previous?.version
    if (conflict.value === 'refresh' || (keepDraft && settingsChanged)) {
      conflict.value = 'review'
    }
  } catch (error) {
    loadError.value = `读取订单设置失败。${requestErrorHint((error as { statusCode?: number })?.statusCode)}`
  } finally {
    loading.value = false
  }
}

async function saveSettings() {
  const current = settings.value
  if (!current || !canSave.value) return
  attemptedSave.value = true
  const receiptDays = days.value
  if (receiptDays === null) return

  saving.value = true
  try {
    const saved = await api.updateSettings({
      auto_receipt_days: receiptDays,
      expected_settings_id: current.settings_id,
      expected_version: current.version,
    })
    settings.value = saved
    draftDays.value = String(saved.auto_receipt_days)
    attemptedSave.value = false
    conflict.value = null
    message.success('订单设置已保存')
  } catch (error) {
    const status = (error as { statusCode?: number })?.statusCode
    if (status === 409) {
      conflict.value = 'refresh'
    } else {
      message.error(`保存订单设置失败。${requestErrorHint(status)}`)
    }
  } finally {
    saving.value = false
  }
}

onMounted(loadSettings)
</script>

<template>
  <NSpace vertical :size="16">
    <div class="page-heading">
      <h2>订单设置</h2>
      <NSpace>
        <NButton @click="navigateTo('/orders')">返回订单管理</NButton>
        <NButton :loading="loading" :disabled="busy" @click="loadSettings">
          <template #icon><RefreshCw :size="16" /></template>
          刷新设置
        </NButton>
      </NSpace>
    </div>

    <NAlert v-if="loadError" type="error" :bordered="false">{{ loadError }}</NAlert>
    <NAlert v-if="conflict === 'refresh'" type="warning" :bordered="false">
      订单设置已变更，待保存的天数已保留。请点击「刷新设置」，核对最新设置后再提交。
    </NAlert>
    <NAlert v-if="conflict === 'review' && !loadError" type="info" :bordered="false">
      已读取最新设置。{{ hasChanges ? '请核对当前设置和生效时间，确认后点击「重新提交」。' : '待保存的天数与当前设置一致。' }}
    </NAlert>

    <NCard title="自动确认收货" size="small">
      <NSpace vertical :size="12">
        <NText depth="3">
          从订单创建时开始计时，默认 30 天。保存后的设置仅适用于此后新建的订单，已创建的订单继续沿用原有规则。
        </NText>
        <NText depth="3">
          订单达到设定天数、已全部交付，且没有进行中的退款或售后时，系统会自动确认收货。
        </NText>
        <NSpin v-if="loading && !settings" size="small" description="正在读取订单设置…" />
        <template v-if="settings">
          <NDescriptions :column="1" size="small">
            <NDescriptionsItem :label="conflict === 'refresh' || loadError ? '上次读取的设置' : '当前设置'">
              {{ settings.auto_receipt_days }} 天
            </NDescriptionsItem>
            <NDescriptionsItem label="生效时间">
              <time :datetime="`${settings.effective_from}Z`">{{ settings.effective_from.replace('T', ' ') }} UTC</time>
            </NDescriptionsItem>
          </NDescriptions>

          <NForm label-placement="top" @submit.prevent="saveSettings">
            <NFormItem
              label="自动确认收货天数"
              :label-props="{ for: 'auto-receipt-days' }"
              :validation-status="validationFeedback ? 'error' : undefined"
              :show-feedback="false"
              required
            >
              <div class="days-field">
                <NInput
                  v-model:value="draftDays"
                  :disabled="busy"
                  :input-props="{
                    id: 'auto-receipt-days',
                    inputmode: 'numeric',
                    'aria-required': true,
                    'aria-invalid': Boolean(validationFeedback),
                    'aria-describedby': validationFeedback ? 'auto-receipt-days-help auto-receipt-days-error' : 'auto-receipt-days-help',
                  }"
                />
                <NText id="auto-receipt-days-help" depth="3">{{ daysRule }}</NText>
                <NText v-if="validationFeedback" id="auto-receipt-days-error" type="error" role="alert">
                  {{ validationFeedback }}
                </NText>
              </div>
            </NFormItem>
            <NButton type="primary" attr-type="submit" :loading="saving" :disabled="!canSave">
              <template #icon><Save :size="16" /></template>
              {{ conflict === 'review' ? '重新提交' : '保存' }}
            </NButton>
          </NForm>
        </template>
      </NSpace>
    </NCard>
  </NSpace>
</template>

<style scoped>
.page-heading {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.page-heading h2 {
  margin: 0;
  font-size: 22px;
}

.days-field {
  display: grid;
  gap: 4px;
  width: min(100%, 320px);
  font-size: 12px;
  margin-bottom: 12px;
}
</style>
