<script setup lang="ts">
import { computed, toRef } from 'vue'
import type { TagProps } from 'naive-ui'
import { RefreshCw } from '@lucide/vue'
import {
  SUPPORT_TICKET_PRIORITY_OPTIONS,
  SUPPORT_TICKET_STATUS_OPTIONS,
} from '~/composables/useSupportTicketApi'
import { useSupportTicketDetail } from '~/composables/useSupportTicketDetail'
import type { SupportServiceType, SupportTicketPriority, SupportTicketStatus } from '~/types/support-ticket'
import { SUPPORT_TICKET_ATTACHMENT_ACCEPT, SUPPORT_TICKET_ATTACHMENT_HINT } from '~/utils/support-ticket'

const props = defineProps<{ ticketId: number | null }>()
const emit = defineEmits<{ updated: [] }>()
const open = defineModel<boolean>('open', { default: false })
const {
  draft, detail, loading, detailError, messages, hasOlder, historyLoading, loadOlder,
  conflict, needsBaseline, confirmConflict, busy, writeDisabled, refreshDetail,
  isAdmin, canClaim, assigneesLoading, assigneesError, assigneeOptions, loadAssignees,
  managementStatus, managementPriority, managementAssignee, saveManagement, saveAssignment,
  updateReplyFiles, canHandle, canSendMessage, sendReply, openAttachment, downloadingAttachments,
} = useSupportTicketDetail(toRef(props, 'ticketId'), open, () => emit('updated'))

const selectableStatusOptions = computed(() => detail.value?.status === 'CLOSED'
  ? SUPPORT_TICKET_STATUS_OPTIONS.filter(option => option.value === 'CLOSED')
  : SUPPORT_TICKET_STATUS_OPTIONS)
const senderLabels = { ADMIN: '管理员', SUPPORT: '客服', CUSTOMER: '客户' }

function statusLabel(status: SupportTicketStatus): string {
  return SUPPORT_TICKET_STATUS_OPTIONS.find(option => option.value === status)?.label ?? status
}

function statusTagType(status: SupportTicketStatus): TagProps['type'] {
  const types: Record<SupportTicketStatus, TagProps['type']> = {
    OPEN: 'warning',
    IN_PROGRESS: 'info',
    RESOLVED: 'success',
    CLOSED: 'default',
  }
  return types[status]
}

function priorityLabel(priority: SupportTicketPriority): string {
  return SUPPORT_TICKET_PRIORITY_OPTIONS.find(option => option.value === priority)?.label ?? priority
}

function priorityTagType(priority: SupportTicketPriority): TagProps['type'] {
  const types: Record<SupportTicketPriority, TagProps['type']> = {
    LOW: 'default',
    MEDIUM: 'warning',
    HIGH: 'error',
  }
  return types[priority]
}

function serviceTypeLabel(serviceType: SupportServiceType): string {
  return serviceType === 'PRE_SALES' ? '售前咨询' : '售后支持'
}

function formatDate(value: string | null | undefined): string {
  if (!value) return '-'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return value
  return date.toLocaleString('zh-CN', { hour12: false })
}

function formatFileSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`
}

</script>

<template>
  <NDrawer v-model:show="open" placement="right" width="min(880px, 96vw)">
    <NDrawerContent :title="detail ? `工单 #${detail.id}` : '工单详情'" closable :native-scrollbar="false">
      <NSpin :show="loading">
        <NAlert v-if="detailError" type="error" :bordered="false" class="detail-alert">
          {{ detailError }}
          <NButton size="small" quaternary :disabled="busy" @click="refreshDetail">重新加载</NButton>
        </NAlert>
        <template v-if="detail && draft">
          <NSpace vertical :size="16">
            <NAlert v-if="conflict" type="warning" title="工单操作冲突" :bordered="false">
              <div>{{ conflict.reason }}。你的草稿已保留。</div>
              <div v-if="needsBaseline">请先刷新，获取最新工单信息。</div>
              <div v-else>请核对最新状态、处理人和沟通记录，然后确认继续。</div>
              <NButton size="small" quaternary :disabled="busy || loading" @click="needsBaseline ? refreshDetail() : confirmConflict()">
                {{ needsBaseline ? '刷新工单' : '确认已核对' }}
              </NButton>
            </NAlert>
            <NCard size="small" title="基本信息">
              <template #header-extra>
                <NSpace size="small">
                  <NButton
                    size="small"
                    quaternary
                    :loading="loading"
                    :disabled="busy"
                    aria-label="刷新当前工单详情"
                    @click="refreshDetail"
                  >
                    <template #icon><RefreshCw :size="16" /></template>
                    刷新
                  </NButton>
                  <NTag :type="priorityTagType(detail.priority)" size="small">
                    {{ priorityLabel(detail.priority) }}优先级
                  </NTag>
                  <NTag :type="statusTagType(detail.status)" size="small">
                    {{ statusLabel(detail.status) }}
                  </NTag>
                </NSpace>
              </template>

              <NDescriptions :column="2" label-placement="left" bordered size="small">
                <NDescriptionsItem label="主题" :span="2">
                  {{ detail.subject }}
                </NDescriptionsItem>
                <NDescriptionsItem label="客户用户名">
                  {{ detail.customer_username }}
                </NDescriptionsItem>
                <NDescriptionsItem label="服务类型">
                  {{ serviceTypeLabel(detail.service_type) }}
                </NDescriptionsItem>
                <NDescriptionsItem label="订单号">
                  {{ detail.order_no || '-' }}
                </NDescriptionsItem>
                <NDescriptionsItem label="处理人">
                  {{ detail.handled_by_username ?? (detail.handled_by ? `用户 #${detail.handled_by}` : '未分配') }}
                </NDescriptionsItem>
                <NDescriptionsItem label="创建时间">
                  {{ formatDate(detail.created_at) }}
                </NDescriptionsItem>
                <NDescriptionsItem label="更新时间">
                  {{ formatDate(detail.updated_at) }}
                </NDescriptionsItem>
                <NDescriptionsItem v-if="detail.replied_at" label="最近回复">
                  {{ formatDate(detail.replied_at) }}
                </NDescriptionsItem>
                <NDescriptionsItem v-if="detail.resolved_at" label="解决时间">
                  {{ formatDate(detail.resolved_at) }}
                </NDescriptionsItem>
                <NDescriptionsItem v-if="detail.closed_at" label="关闭时间">
                  {{ formatDate(detail.closed_at) }}
                </NDescriptionsItem>
              </NDescriptions>
            </NCard>

            <NCard v-if="isAdmin || canClaim" size="small" title="工单分配">
              <template v-if="isAdmin">
                <NFormItem label="处理人">
                  <NSelect
                    v-model:value="managementAssignee"
                    :options="assigneeOptions"
                    :loading="assigneesLoading"
                    :disabled="assigneesLoading || assigneesError || draft.pending === 'assignment'"
                    filterable
                  />
                </NFormItem>
                <NSpace justify="end">
                  <NButton v-if="assigneesError" @click="loadAssignees">重试加载处理人</NButton>
                  <NButton
                    v-else
                    type="primary"
                    secondary
                    :loading="draft.pending === 'assignment'"
                    :disabled="writeDisabled || assigneesLoading || managementAssignee === (detail.handled_by ?? 0)"
                    @click="saveAssignment"
                  >
                    {{ managementAssignee === 0 ? '取消分配' : detail.handled_by ? '确认转派' : '确认分配' }}
                  </NButton>
                </NSpace>
              </template>
              <NSpace v-else align="center" justify="space-between">
                <NText depth="3">认领后可以更新工单并回复客户。</NText>
                <NButton
                  type="primary"
                  secondary
                  :loading="draft.pending === 'assignment'"
                  :disabled="writeDisabled"
                  @click="saveAssignment"
                >
                  认领工单
                </NButton>
              </NSpace>
            </NCard>

            <NCard v-if="canHandle" size="small" title="处理设置">
              <NGrid cols="1 s:2" :x-gap="16" responsive="screen">
                <NFormItemGi label="工单状态">
                  <NSelect
                    v-model:value="managementStatus"
                    :options="selectableStatusOptions"
                    :disabled="detail.status === 'CLOSED' || draft.pending === 'update'"
                  />
                </NFormItemGi>
                <NFormItemGi label="优先级">
                  <NSelect
                    v-model:value="managementPriority"
                    :options="SUPPORT_TICKET_PRIORITY_OPTIONS"
                    :disabled="draft.pending === 'update'"
                  />
                </NFormItemGi>
              </NGrid>
              <NSpace justify="end">
                <NButton type="primary" :loading="draft.pending === 'update'" :disabled="writeDisabled" @click="saveManagement">
                  保存处理信息
                </NButton>
              </NSpace>
            </NCard>

            <NCard size="small" title="沟通记录">
              <template #header-extra>
                <NText depth="3">
                  共 {{ detail.message_pagination.total }} 条后续消息
                </NText>
              </template>

              <NSpace vertical :size="12">
                <NSpace v-if="hasOlder" justify="center">
                  <NButton size="small" secondary :loading="historyLoading" :disabled="loading" @click="loadOlder">
                    加载更早的消息
                  </NButton>
                </NSpace>

                <div v-else class="message-row customer-message">
                  <div class="message-meta">
                    <span>客户 {{ detail.customer_username }} · 初始问题</span>
                    <span>{{ formatDate(detail.created_at) }}</span>
                  </div>
                  <div class="message-bubble">
                    {{ detail.content }}
                  </div>
                </div>

                <div
                  v-for="item in messages"
                  :key="item.id"
                  class="message-row"
                  :class="item.sender_type === 'CUSTOMER' ? 'customer-message' : 'admin-message'"
                >
                  <div class="message-meta">
                    <span>
                      {{ senderLabels[item.sender_type] }} {{ item.sender_username }}
                    </span>
                    <span>{{ formatDate(item.created_at) }}</span>
                  </div>
                  <div class="message-bubble">
                    <div v-if="item.content" class="message-content">
                      {{ item.content }}
                    </div>
                    <div v-if="item.attachments.length" class="attachment-list">
                      <button
                        v-for="attachment in item.attachments"
                        :key="attachment.id"
                        class="attachment-link"
                        type="button"
                        :disabled="downloadingAttachments.has(attachment.id)"
                        :aria-busy="downloadingAttachments.has(attachment.id)"
                        @click="openAttachment(attachment)"
                      >
                        <span>{{ attachment.file_name }}</span>
                        <small>{{ formatFileSize(attachment.size_bytes) }}</small>
                      </button>
                    </div>
                  </div>
                </div>

              </NSpace>
            </NCard>

            <NCard v-if="canHandle" size="small" title="公开回复">
              <NAlert v-if="!canSendMessage" type="warning" :bordered="false" style="margin-bottom: 12px">
                已关闭的工单不能继续发送消息。
              </NAlert>
              <NInput
                v-model:value="draft.content"
                type="textarea"
                :rows="5"
                maxlength="5000"
                show-count
                placeholder="输入回复内容，或只发送附件"
                :disabled="!canSendMessage || draft.pending === 'message'"
              />
              <NText depth="3" class="upload-tip">客户可见，正文最多 5000 个字符。正文和附件至少填写一项。</NText>
              <NText v-if="isAdmin && detail.handled_by === null && canSendMessage" depth="3" class="upload-tip">
                公开回复未分配的工单后，你将成为处理人。
              </NText>
              <div class="upload-block">
                <NUpload
                  :key="detail.id"
                  :file-list="draft.uploads"
                  :accept="SUPPORT_TICKET_ATTACHMENT_ACCEPT"
                  multiple
                  :default-upload="false"
                  :disabled="!canSendMessage || draft.pending === 'message'"
                  @update:file-list="updateReplyFiles"
                >
                  <NButton :disabled="!canSendMessage || draft.pending === 'message'">
                    选择附件
                  </NButton>
                </NUpload>
                <NText depth="3" class="upload-tip">
                  {{ SUPPORT_TICKET_ATTACHMENT_HINT }}
                </NText>
                <NText v-if="draft.uploadError" type="error" class="upload-tip" role="alert">
                  {{ draft.uploadError }}
                </NText>
              </div>
              <NSpace justify="end">
                <NButton
                  type="primary"
                  :loading="draft.pending === 'message'"
                  :disabled="writeDisabled || !canSendMessage"
                  @click="sendReply"
                >
                  发送公开回复
                </NButton>
              </NSpace>
            </NCard>
          </NSpace>
        </template>

        <NEmpty v-else-if="!loading && !detailError" description="未找到工单详情" />
      </NSpin>
    </NDrawerContent>
  </NDrawer>
</template>

<style scoped>
.detail-alert {
  margin-bottom: 12px;
}

.message-row {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.message-meta {
  display: flex;
  justify-content: space-between;
  gap: 16px;
  color: #8c8c8c;
  font-size: 12px;
}

.message-bubble {
  max-width: 82%;
  padding: 10px 12px;
  border-radius: 10px;
  line-height: 1.65;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.customer-message {
  align-items: flex-start;
}

.customer-message .message-bubble {
  background: #f5f5f5;
  border: 1px solid #e5e7eb;
}

.admin-message {
  align-items: flex-end;
}

.admin-message .message-meta {
  flex-direction: row-reverse;
}

.admin-message .message-bubble {
  color: #0b5d35;
  background: #eaf8f0;
  border: 1px solid #b7e4c7;
}

.message-content + .attachment-list {
  margin-top: 10px;
}

.attachment-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.attachment-link {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  min-width: 240px;
  padding: 7px 9px;
  color: inherit;
  text-decoration: none;
  font: inherit;
  cursor: pointer;
  background: rgb(255 255 255 / 70%);
  border: 1px solid rgb(0 0 0 / 8%);
  border-radius: 6px;
}

.attachment-link:hover {
  border-color: #18a058;
}

.attachment-link small {
  flex: none;
  color: #8c8c8c;
}

.upload-block {
  margin: 12px 0;
}

.upload-tip {
  display: block;
  margin-top: 6px;
  font-size: 12px;
}

@media (max-width: 640px) {
  .message-bubble {
    max-width: 94%;
  }

  .message-meta {
    flex-direction: column;
    gap: 2px;
  }

  .admin-message .message-meta {
    flex-direction: column;
    align-items: flex-end;
  }

  .attachment-link {
    min-width: 0;
  }
}
</style>
