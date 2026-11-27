import { computed, onScopeDispose, reactive, ref, shallowRef, watch, type Ref } from 'vue'
import { useDialog, useMessage, type UploadFileInfo } from 'naive-ui'
import { createSupportTicketIdempotencyKey, useSupportTicketApi } from '~/composables/useSupportTicketApi'
import type {
  AssignSupportTicketPayload,
  SupportTicketActor,
  SupportTicketAssignee,
  SupportTicketAttachment,
  SupportTicketDetail,
  SupportTicketMessage,
  SupportTicketPriority,
  SupportTicketStatus,
  UpdateSupportTicketPayload,
} from '~/types/support-ticket'
import {
  mergeSupportTicketMessages,
  supportTicketAttachmentError,
  supportTicketErrorMessage,
  supportTicketErrorStatus,
} from '~/utils/support-ticket'

type Write = 'update' | 'assignment' | 'message'
type Attempt<T> = { payload: T; key: string; startedAt: number }
type Management = Omit<UpdateSupportTicketPayload, 'version'>

interface TicketDraft {
  status?: SupportTicketStatus
  priority?: SupportTicketPriority
  assigneeId?: number
  content: string
  uploads: UploadFileInfo[]
  uploadError: string | null
  pending?: Write
  managementAttempt?: Attempt<UpdateSupportTicketPayload> & { intent: Management }
  assignmentAttempt?: AssignSupportTicketPayload
  replyAttempt?: Attempt<{ content: string | null; files: File[] }>
  baseline?: Pick<SupportTicketDetail, 'status' | 'priority' | 'handled_by'>
  needsBaseline: boolean
  conflict?: { reason: string; rebase?: 'update' | 'assignment' }
}

interface TicketView {
  ticketId: number
  actor: SupportTicketActor
  draft: TicketDraft
}

const operationLabels: Record<Write, string> = {
  update: '保存处理信息',
  assignment: '更新处理人',
  message: '发送公开回复',
}

function sameReply(first: { content: string | null; files: File[] }, second: typeof first): boolean {
  return first.content === second.content && first.files.length === second.files.length
    && first.files.every((file, index) => file === second.files[index])
}

export function useSupportTicketDetail(ticketId: Ref<number | null>, open: Ref<boolean>, onUpdated: () => void) {
  const api = useSupportTicketApi()
  const configuredRetrySeconds = Number(useRuntimeConfig().public.supportTicketIdempotencyTtlSeconds)
  const retrySeconds = Number.isSafeInteger(configuredRetrySeconds) && configuredRetrySeconds > 0 ? configuredRetrySeconds : 900
  const message = useMessage()
  const dialog = useDialog()
  const drafts = new Map<number, TicketDraft>()
  const view = shallowRef<TicketView | null>(null)
  const draft = computed(() => view.value?.draft)
  const detail = shallowRef<SupportTicketDetail | null>(null)
  const messages = shallowRef<SupportTicketMessage[]>([])
  const hasOlder = ref(false)
  const loading = ref(false)
  const historyLoading = ref(false)
  const detailError = ref<string | null>(null)
  const assignees = shallowRef<SupportTicketAssignee[]>([])
  const assigneesLoading = ref(false)
  const assigneesError = ref(false)
  const downloadingAttachments = ref(new Set<number>())
  const conflict = computed(() => draft.value?.conflict)
  const needsBaseline = computed(() => draft.value?.needsBaseline ?? false)
  const busy = computed(() => Boolean(draft.value?.pending))
  const isAdmin = computed(() => view.value?.actor.role === 'ADMIN')
  const canClaim = computed(() => view.value?.actor.role === 'SUPPORT' && detail.value?.handled_by === null
    && detail.value.status !== 'CLOSED' && detail.value.customer_id !== view.value.actor.id)
  const canHandle = computed(() => Boolean(detail.value && (isAdmin.value
    || (detail.value.handled_by === view.value?.actor.id && detail.value.customer_id !== view.value?.actor.id))))
  const canSendMessage = computed(() => canHandle.value && detail.value?.status !== 'CLOSED')
  const writeDisabled = computed(() => Boolean(!detail.value || loading.value || busy.value
    || detailError.value || needsBaseline.value || conflict.value || !Number.isSafeInteger(detail.value.version)))
  let latestSequence = 0
  let historySequence = 0

  const managementStatus = computed({
    get: () => draft.value?.status ?? detail.value?.status ?? null,
    set: value => {
      if (draft.value) draft.value.status = value && value !== detail.value?.status ? value : undefined
    },
  })
  const managementPriority = computed({
    get: () => draft.value?.priority ?? detail.value?.priority ?? null,
    set: value => {
      if (draft.value) draft.value.priority = value && value !== detail.value?.priority ? value : undefined
    },
  })
  const managementAssignee = computed({
    get: () => draft.value?.assigneeId ?? detail.value?.handled_by ?? 0,
    set: value => {
      if (draft.value) draft.value.assigneeId = value === (detail.value?.handled_by ?? 0) ? undefined : value
    },
  })

  const assigneeOptions = computed(() => {
    const options = [
      { label: '未分配', value: 0 },
      ...assignees.value.map(user => ({ label: user.username, value: user.id })),
    ]
    const handler = detail.value?.handled_by
    if (handler && !options.some(option => option.value === handler)) {
      options.push({ label: detail.value?.handled_by_username ?? `用户 #${handler}`, value: handler })
    }
    return options
  })

  function closeUnavailable(current: TicketView, status: number) {
    if (current !== view.value) return
    drafts.delete(current.ticketId)
    open.value = false
    message.warning(status === 403 ? '当前会话已无权查看此工单，列表已刷新。' : '此工单已无法查看，列表已刷新。')
    onUpdated()
  }

  async function loadLatest(current = view.value, supersede = false) {
    if (!current || current !== view.value || (loading.value && !supersede)) return
    const sequence = ++latestSequence
    historySequence++
    historyLoading.value = false
    loading.value = true
    detailError.value = null
    try {
      const data = await api.getOne(current.ticketId, current.actor.id)
      if (current !== view.value || sequence !== latestSequence) return
      const source = current.draft
      const previous = source.baseline
      const statusDrift = source.status !== undefined && source.status !== data.status && previous?.status !== data.status
      const priorityDrift = source.priority !== undefined && source.priority !== data.priority && previous?.priority !== data.priority
      const assignmentDrift = source.assigneeId !== undefined && source.assigneeId !== (data.handled_by ?? 0)
        && previous?.handled_by !== data.handled_by
      if (previous && !source.conflict && (statusDrift || priorityDrift || assignmentDrift)) {
        source.conflict = { reason: '工单中有待保存的字段已更新，请核对最新值' }
      }
      const completed = source.status === data.status || source.priority === data.priority
        || source.assigneeId === (data.handled_by ?? 0)
      if (source.status === data.status || data.status === 'CLOSED') source.status = undefined
      if (source.priority === data.priority) source.priority = undefined
      if (source.assigneeId === (data.handled_by ?? 0)) source.assigneeId = undefined
      if (completed && !source.conflict) message.info('最新工单已包含部分或全部待保存的变更。')
      source.baseline = { status: data.status, priority: data.priority, handled_by: data.handled_by }
      const existing = new Set(messages.value.map(item => item.id))
      // Preserve contiguous history when the latest page overlaps it.
      if (data.message_pagination.has_more && data.messages.some(item => existing.has(item.id))) {
        messages.value = mergeSupportTicketMessages(messages.value, data.messages)
      } else {
        messages.value = mergeSupportTicketMessages([], data.messages)
        hasOlder.value = data.message_pagination.has_more
      }
      detail.value = data
      current.draft.needsBaseline = false
      const { conflict, managementAttempt, assignmentAttempt } = current.draft
      if (conflict?.rebase === 'update' && managementAttempt?.payload.version !== data.version) {
        current.draft.managementAttempt = undefined
      }
      if (conflict?.rebase === 'assignment' && assignmentAttempt?.version !== data.version) {
        current.draft.assignmentAttempt = undefined
      }
    } catch (error) {
      if (current !== view.value || sequence !== latestSequence) return
      detailError.value = `加载工单详情失败：${supportTicketErrorMessage(error)}`
      const status = supportTicketErrorStatus(error)
      if (status === 403 || status === 404) closeUnavailable(current, status)
    } finally {
      if (current === view.value && sequence === latestSequence) loading.value = false
    }
  }

  async function loadAssignees() {
    const current = view.value
    if (!current || current.actor.role !== 'ADMIN' || assigneesLoading.value) return
    assigneesLoading.value = true
    assigneesError.value = false
    try {
      const data = await api.listAssignees(current.actor.id)
      if (current === view.value) assignees.value = data.list
    } catch {
      if (current === view.value) assigneesError.value = true
    } finally {
      if (current === view.value) assigneesLoading.value = false
    }
  }

  async function loadOlder() {
    const current = view.value
    const beforeId = messages.value[0]?.id
    if (!current || beforeId === undefined || !hasOlder.value || loading.value || historyLoading.value) return
    const sequence = ++historySequence
    historyLoading.value = true
    try {
      const data = await api.getOne(current.ticketId, current.actor.id, beforeId)
      if (current !== view.value || sequence !== historySequence) return
      const older = data.messages.filter(item => item.id !== beforeId)
      messages.value = mergeSupportTicketMessages(older, messages.value)
      hasOlder.value = messages.value[0]?.id !== beforeId && data.message_pagination.has_more
    } catch (error) {
      if (current === view.value && sequence === historySequence) {
        const status = supportTicketErrorStatus(error)
        if (status === 403 || status === 404) await loadLatest(current, true)
        if (current === view.value) message.error(`加载历史消息失败：${supportTicketErrorMessage(error)}`)
      }
    } finally {
      if (current === view.value && sequence === historySequence) historyLoading.value = false
    }
  }

  function refreshDetail() {
    if (!busy.value) return loadLatest()
  }

  function confirmConflict() {
    if (detail.value && !loading.value && !needsBaseline.value && draft.value) draft.value.conflict = undefined
  }

  async function runWrite(current: TicketView, operation: Write, perform: () => Promise<void>) {
    const source = current.draft
    source.pending = operation
    try {
      await perform()
      source.needsBaseline = true
      if (drafts.get(current.ticketId) !== source) return
      if (view.value?.draft === source) message.success(`${operationLabels[operation]}成功`)
      onUpdated()
    } catch (error) {
      if (drafts.get(current.ticketId) !== source) return
      const reason = supportTicketErrorMessage(error)
      const status = supportTicketErrorStatus(error)
      if (status === 409) {
        const pendingResult = /仍在处理|无法确认/.test(reason)
        source.conflict = {
          reason,
          rebase: operation !== 'message' && !pendingResult ? operation : undefined,
        }
        source.needsBaseline = true
        onUpdated()
      } else if (operation === 'assignment' && (status === 400 || status === 408 || status === undefined || status >= 500)) {
        source.assignmentAttempt = undefined
        source.conflict = { reason: status === 400 ? reason : '分配结果需要核对，请查看最新处理人和可选人员' }
        source.needsBaseline = true
        onUpdated()
      } else {
        if (status === 403 || status === 404) {
          source.needsBaseline = true
          onUpdated()
        }
        if (view.value?.draft === source) message.error(`${operationLabels[operation]}失败：${reason}`)
      }
    } finally {
      if (source.needsBaseline && view.value?.draft === source) {
        // A reopened drawer may still have a GET started before this write finished.
        await loadLatest(view.value, true)
        if (source.conflict && operation === 'assignment' && view.value?.draft === source) void loadAssignees()
      }
      source.pending = undefined
    }
  }

  function confirmExpiredAttempt(current: TicketView, attempt: Attempt<unknown> | undefined, operation: 'update' | 'message') {
    if (!attempt || Date.now() - attempt.startedAt < retrySeconds * 1000) return false
    if (operation === 'update') current.draft.managementAttempt = undefined
    else current.draft.replyAttempt = undefined
    current.draft.conflict = { reason: '上次请求已超过重试时限，请核对最新工单和沟通记录后再提交' }
    current.draft.needsBaseline = true
    void loadLatest(current, true)
    return true
  }

  function saveManagement() {
    const current = view.value
    const baseline = detail.value
    if (!current || !baseline || writeDisabled.value || !canHandle.value) return
    const source = current.draft
    const previous = source.managementAttempt
    const { status, priority } = source
    const retry = previous && previous.intent.status === status && previous.intent.priority === priority
    if (confirmExpiredAttempt(current, retry ? previous : undefined, 'update')) return
    const changes: Management = retry ? previous.payload : {
      status: status !== baseline.status ? status : undefined,
      priority: priority !== baseline.priority ? priority : undefined,
    }
    if (!changes.status && !changes.priority) return
    if (baseline.status === 'CLOSED' && changes.status && changes.status !== 'CLOSED') {
      message.warning('此工单已关闭，请将工单状态恢复为已关闭后再保存优先级。')
      return
    }
    const attempt = retry ? previous : {
      payload: { status: changes.status, priority: changes.priority, version: baseline.version },
      key: createSupportTicketIdempotencyKey('update'),
      startedAt: Date.now(),
      intent: { status, priority },
    }
    const submit = () => {
      if (current !== view.value || baseline !== detail.value || writeDisabled.value
        || source.status !== status || source.priority !== priority) return
      source.managementAttempt = attempt
      return runWrite(current, 'update', async () => {
        await api.update(current.ticketId, attempt.payload, attempt.key, current.actor.id)
        if (source.status === status) source.status = undefined
        if (source.priority === priority) source.priority = undefined
        source.managementAttempt = undefined
      })
    }
    if (changes.status === 'CLOSED' && !retry) {
      dialog.warning({
        title: '确认关闭工单',
        content: '关闭后无法重新打开或继续回复。',
        positiveText: '确认关闭',
        negativeText: '取消',
        onPositiveClick: submit,
      })
      return
    }
    return submit()
  }

  function saveAssignment() {
    const current = view.value
    const baseline = detail.value
    if (!current || !baseline || writeDisabled.value) return
    const source = current.draft
    const assigneeId = isAdmin.value ? managementAssignee.value : current.actor.id
    if ((!isAdmin.value && !canClaim.value) || assigneeId === (baseline.handled_by ?? 0)) return
    if (isAdmin.value && assigneeId !== 0 && !assignees.value.some(user => user.id === assigneeId)) {
      message.warning('请选择当前可分配的处理人，或选择未分配。')
      return
    }
    const previous = source.assignmentAttempt
    const attempt = previous?.assignee_id === assigneeId ? previous : { version: baseline.version, assignee_id: assigneeId }
    source.assignmentAttempt = attempt
    return runWrite(current, 'assignment', async () => {
      await api.assign(current.ticketId, attempt, current.actor.id)
      if (source.assigneeId === assigneeId) source.assigneeId = undefined
      source.assignmentAttempt = undefined
    })
  }

  function updateReplyFiles(uploads: UploadFileInfo[]) {
    const source = draft.value
    if (!source || source.pending === 'message') return
    const files = uploads.flatMap(item => item.file ? [item.file] : [])
    const error = files.length === uploads.length ? supportTicketAttachmentError(files) : '请重新选择附件文件。'
    source.uploadError = error ? `附件未添加。${error}` : null
    if (!error) source.uploads = uploads
  }

  function sendReply() {
    const current = view.value
    if (!current || writeDisabled.value || !canSendMessage.value) return
    const source = current.draft
    const content = source.content.trim()
    if (content.length > 5000) {
      message.warning('公开回复正文最多 5000 个字符。')
      return
    }
    const files = source.uploads.flatMap(item => item.file ? [item.file] : [])
    const invalid = supportTicketAttachmentError(files)
    if (invalid) {
      source.uploadError = invalid
      return
    }
    if (!content && files.length === 0) {
      message.warning('公开回复正文和附件至少填写一项。')
      return
    }
    const payload = { content: content || null, files }
    const previous = source.replyAttempt
    const retry = previous && sameReply(previous.payload, payload) ? previous : undefined
    if (confirmExpiredAttempt(current, retry, 'message')) return
    const attempt = retry ?? {
      payload,
      key: createSupportTicketIdempotencyKey('message'),
      startedAt: Date.now(),
    }
    source.replyAttempt = attempt
    return runWrite(current, 'message', async () => {
      await api.sendMessage(current.ticketId, payload.content, payload.files, attempt.key, current.actor.id)
      if (sameReply(payload, {
        content: source.content.trim() || null,
        files: source.uploads.flatMap(item => item.file ? [item.file] : []),
      })) {
        source.content = ''
        source.uploads = []
        source.uploadError = null
      }
      source.replyAttempt = undefined
    })
  }

  async function openAttachment(attachment: SupportTicketAttachment) {
    const current = view.value
    if (!current || downloadingAttachments.value.has(attachment.id)) return
    downloadingAttachments.value.add(attachment.id)
    try {
      const file = await api.downloadAttachment(current.ticketId, attachment.id, current.actor.id)
      if (current !== view.value) return
      const link = document.createElement('a')
      const url = URL.createObjectURL(file)
      try {
        link.href = url
        link.download = attachment.file_name || `附件-${attachment.id}`
        document.body.append(link)
        link.click()
      } finally {
        link.remove()
        setTimeout(() => URL.revokeObjectURL(url), 1000)
      }
    } catch (error) {
      if (current !== view.value) return
      const status = supportTicketErrorStatus(error)
      if (status === 403 || status === 404) {
        await loadLatest(current, true)
        if (current !== view.value) return
      }
      message.error(`下载附件失败：${supportTicketErrorMessage(error)}`)
    } finally {
      if (current === view.value) downloadingAttachments.value.delete(attachment.id)
    }
  }

  watch([() => api.actor.value?.id, () => api.actor.value?.role], () => drafts.clear(), { flush: 'sync' })
  watch([open, ticketId, () => api.actor.value?.id, () => api.actor.value?.role], ([visible, id]) => {
    view.value = null
    detail.value = null
    messages.value = []
    hasOlder.value = false
    loading.value = false
    historyLoading.value = false
    detailError.value = null
    assignees.value = []
    assigneesLoading.value = false
    assigneesError.value = false
    downloadingAttachments.value.clear()
    const actor = api.actor.value
    if (!visible || id === null || !actor) return
    let source = drafts.get(id)
    if (!source) {
      source = reactive<TicketDraft>({ content: '', uploads: [], uploadError: null, needsBaseline: false })
      drafts.set(id, source)
    }
    view.value = { ticketId: id, actor, draft: source }
    void loadLatest()
    void loadAssignees()
  }, { flush: 'sync', immediate: true })

  onScopeDispose(() => {
    view.value = null
    drafts.clear()
  })

  return {
    draft, detail, loading, detailError, messages, hasOlder, historyLoading, loadOlder,
    conflict, needsBaseline, confirmConflict, busy, writeDisabled, refreshDetail,
    isAdmin, canClaim, assigneesLoading, assigneesError, assigneeOptions, loadAssignees,
    managementStatus, managementPriority, managementAssignee, saveManagement, saveAssignment,
    updateReplyFiles, canHandle, canSendMessage, sendReply, openAttachment, downloadingAttachments,
  }
}
