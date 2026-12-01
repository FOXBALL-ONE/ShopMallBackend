<script setup lang="ts">
import { useCustomerSupportTickets } from '~/composables/useCustomerSupportTickets'

definePageMeta({ middleware: ['customer-auth'] })

const {
  t, formatDate, formatBytes, serviceTypeLabel, priorityLabel, ticketStatusLabel, ticketStatusTone,
  profile, tickets, activeFilter, statusFilterOptions, page, totalPages, pageLabel, resultLabel,
  isLoading, isRefreshing, requestError, setFilter, changePage, refreshSupport, retrySeconds,
  ticketForm, serviceOptions, priorityOptions, isCreateFormOpen, isCreating, createError, openCreateForm,
  closeCreateForm, createTicket, createReview, orderSearch, orderError, availableOrderOptions, isLoadingOrders,
  isSearchingOrder, isVerifyingOrder, hasMoreOrders, searchOrder, loadMoreOrders,
  selectedTicketId, ticketDetail, detailPanel, isDetailLoading, detailError, historyError, attachmentError,
  ticketTimeline, selectedTicketIsClosed, openTicket, loadDetail, canLoadEarlierMessages,
  isLoadingEarlierMessages, loadEarlierMessages, messageDraft, messageFiles, messageFileInput, messageError,
  closeError, ticketActionsDisabled, isSendingMessage, isClosingTicket, supportTicketAttachmentAccept,
  downloadAttachment, downloadingAttachmentIds, onMessageFilesChange, removeMessageFile, sendMessage, closeTicket
} = useCustomerSupportTickets()

useHead(() => ({
  title: t('accountSupport.seoTitle'),
  meta: [{ name: 'description', content: t('accountSupport.seoDescription') }]
}))
</script>

<template>
  <CustomerAccountShell
    :eyebrow="t('accountSupport.eyebrow')"
    :title="t('accountSupport.title')"
    :intro="t('accountSupport.intro')"
    :profile="profile"
  >
    <div v-if="isLoading" class="tickets-loading" aria-live="polite">
      <div class="tickets-loading-toolbar" />
      <div v-for="index in 4" :key="index" class="tickets-loading-card" />
    </div>

    <template v-else>
      <p v-if="retrySeconds.read" role="status">{{ t('accountSupport.retryAfter', { seconds: retrySeconds.read }) }}</p>
       <div v-if="requestError" class="account-notice account-notice-warning" role="status">
        <UIcon name="i-lucide-info" /><span>{{ requestError }}</span><button type="button" :disabled="!!retrySeconds.read" @click="refreshSupport">{{ t('accountSupport.refresh') }}</button>
      </div>

      <section class="tickets-toolbar">
        <div>
          <p class="store-eyebrow">{{ t('accountSupport.conversations') }}</p>
          <h2>{{ resultLabel }}</h2>
          <p>{{ t('accountSupport.conversationsCopy') }}</p>
        </div>
        <div class="tickets-toolbar-actions">
          <button class="refresh-button" type="button" :disabled="isRefreshing || !!retrySeconds.read" @click="refreshSupport">
            <UIcon :name="isRefreshing ? 'i-lucide-loader-circle' : 'i-lucide-refresh-cw'" :class="{ 'is-spinning': isRefreshing }" /> {{ isRefreshing ? t('accountSupport.refreshing') : t('accountSupport.refresh') }}
          </button>
          <button class="store-button ticket-create-button" type="button" @click="isCreateFormOpen ? closeCreateForm() : openCreateForm()">
            <UIcon :name="isCreateFormOpen ? 'i-lucide-x' : 'i-lucide-message-square-plus'" /> {{ isCreateFormOpen ? t('accountSupport.cancelRequest') : t('accountSupport.startRequest') }}
          </button>
        </div>
      </section>

      <section v-if="isCreateFormOpen" class="ticket-create-panel" aria-labelledby="ticket-create-heading">
        <div class="ticket-create-heading">
          <div><p class="panel-kicker">{{ t('accountSupport.newRequest') }}</p><h2 id="ticket-create-heading">{{ t('accountSupport.createTitle') }}</h2></div>
          <p>{{ t('accountSupport.createCopy') }}</p>
        </div>
        <form class="ticket-form" @submit.prevent="createTicket()">
          <label class="ticket-field"><span>{{ t('accountSupport.helpType') }}</span><select v-model="ticketForm.serviceType" :disabled="isCreating"><option v-for="value in serviceOptions" :key="value" :value="value">{{ serviceTypeLabel(value) }}</option></select></label>
          <label class="ticket-field"><span>{{ t('accountSupport.priorityLabel') }}</span><select v-model="ticketForm.priority" :disabled="isCreating"><option v-for="value in priorityOptions" :key="value" :value="value">{{ priorityLabel(value) }}</option></select></label>
          <div v-if="ticketForm.serviceType === 'AFTER_SALES'" class="support-order-picker ticket-field-wide">
            <label class="ticket-field">
              <span>{{ t('accountSupport.searchOrder') }}</span>
              <input v-model="orderSearch" type="search" autocomplete="off" :placeholder="t('accountSupport.searchOrderPlaceholder')" :disabled="isCreating" @keydown.enter.prevent="searchOrder">
            </label>
            <button class="outline-button" type="button" :disabled="isCreating || isSearchingOrder || !orderSearch.trim() || !!retrySeconds.read" @click="searchOrder">{{ t(isSearchingOrder ? 'accountSupport.loading' : 'accountSupport.findExactOrder') }}</button>
            <label class="ticket-field">
              <span>{{ t('accountSupport.orderLabel') }} <small>{{ t('accountSupport.orderRequired') }}</small></span>
              <select v-model="ticketForm.orderNo" :disabled="isCreating || isVerifyingOrder">
                <option value="">{{ t('accountSupport.selectOrder') }}</option>
                <option v-for="orderNo in availableOrderOptions" :key="orderNo" :value="orderNo">{{ orderNo }}</option>
              </select>
            </label>
            <button v-if="hasMoreOrders" class="outline-button" type="button" :disabled="isLoadingOrders || isCreating || !!retrySeconds.read" @click="loadMoreOrders">{{ t(isLoadingOrders ? 'accountSupport.loading' : 'accountSupport.loadMoreOrders') }}</button>
            <small v-if="!isLoadingOrders && !availableOrderOptions.length">{{ t(orderSearch.trim() ? 'accountSupport.noMatchingOrders' : 'accountSupport.noOrders') }}</small>
            <small v-if="orderError" role="alert">{{ orderError }}</small>
          </div>
          <label class="ticket-field ticket-field-wide"><span>{{ t('accountSupport.subject') }} <em>{{ ticketForm.subject.trim().length }}/120</em></span><input v-model="ticketForm.subject" :disabled="isCreating" type="text" maxlength="120" :placeholder="t('accountSupport.subjectPlaceholder')" autocomplete="off"></label>
          <label class="ticket-field ticket-field-wide"><span>{{ t('accountSupport.helpMessage') }} <em>{{ ticketForm.content.trim().length }}/5000</em></span><textarea v-model="ticketForm.content" :disabled="isCreating" rows="5" maxlength="5000" :placeholder="t('accountSupport.messagePlaceholder')" /><small>{{ t('accountSupport.attachmentHint') }}</small></label>
          <div v-if="createError" class="ticket-form-error" role="alert"><UIcon name="i-lucide-circle-alert" /> {{ createError }}</div>
          <ul v-if="createReview?.candidates.length" class="ticket-field-wide review-candidates" :aria-label="t('accountSupport.requestList')">
            <li v-for="candidate in createReview.candidates" :key="candidate.id">
              <span>{{ t('accountSupport.requestNumber', { number: candidate.id }) }} · {{ candidate.subject }} · {{ ticketStatusLabel(candidate.status) }} · {{ formatDate(candidate.created_at, 'long') }}</span>
              <button class="ticket-open-button" type="button" :aria-expanded="selectedTicketId === candidate.id" @click="openTicket(candidate.id, true)">
                {{ t(selectedTicketId === candidate.id ? 'accountSupport.close' : 'accountSupport.open') }}
              </button>
            </li>
          </ul>
          <p v-if="retrySeconds.create" class="ticket-field-wide" role="status">{{ t('accountSupport.retryAfter', { seconds: retrySeconds.create }) }}</p>
          <div class="ticket-form-actions ticket-field-wide">
            <button class="text-button" type="button" :disabled="isCreating" @click="closeCreateForm">{{ t('accountSupport.cancel') }}</button>
            <button v-if="createReview" class="store-button" type="button" :disabled="isCreating || isVerifyingOrder || !!retrySeconds.create" @click="createTicket(true)">
              <UIcon name="i-lucide-message-square-plus" /> {{ t('accountSupport.newRequest') }}
            </button>
            <button v-else class="store-button" type="submit" :disabled="isCreating || isVerifyingOrder || !!retrySeconds.create">
              <UIcon :name="isCreating ? 'i-lucide-loader-circle' : 'i-lucide-send'" :class="{ 'is-spinning': isCreating }" /> {{ isCreating ? t('accountSupport.sending') : t('accountSupport.sendRequest') }}
            </button>
          </div>
        </form>
      </section>

      <nav :aria-busy="isRefreshing" class="ticket-filters" :aria-label="t('accountSupport.filterLabel')">
        <button v-for="filter in statusFilterOptions" :key="filter.value" type="button" :class="{ active: activeFilter === filter.value }" :disabled="!!retrySeconds.read" :aria-pressed="activeFilter === filter.value" @click="setFilter(filter.value)">{{ filter.label }}</button>
      </nav>

      <section v-if="!tickets.length && !isRefreshing" class="tickets-empty">
        <span class="empty-ticket-mark">05</span>
        <div>
          <p class="panel-kicker">{{ t('accountSupport.emptyEyebrow') }}</p>
          <h2>{{ activeFilter === 'ALL' ? t('accountSupport.emptyAllTitle') : t('accountSupport.emptyFilteredTitle') }}</h2>
          <p>{{ activeFilter === 'ALL' ? t('accountSupport.emptyAllCopy') : t('accountSupport.emptyFilteredCopy') }}</p>
          <button v-if="activeFilter === 'ALL'" class="store-button" type="button" @click="openCreateForm()">
            <UIcon name="i-lucide-message-square-plus" /> {{ t('accountSupport.startRequest') }}
          </button>
          <button v-else class="outline-button" type="button" @click="setFilter('ALL')">{{ t('accountSupport.viewAll') }}</button>
        </div>
      </section>

      <section v-else class="ticket-list" :aria-label="t('accountSupport.requestList')">
        <article v-for="ticket in tickets" :key="ticket.id" class="ticket-card" :class="{ 'is-selected': selectedTicketId === ticket.id }">
          <div class="ticket-card-index">{{ String(ticket.id).padStart(2, '0') }}</div>
          <div class="ticket-card-main">
            <div class="ticket-card-topline"><span class="ticket-service"><UIcon :name="ticket.service_type === 'AFTER_SALES' ? 'i-lucide-package-search' : 'i-lucide-sparkles'" /> {{ serviceTypeLabel(ticket.service_type) }}</span><span class="ticket-status" :class="`tone-${ticketStatusTone(ticket.status)}`">{{ ticketStatusLabel(ticket.status) }}</span></div>
            <h3>{{ ticket.subject }}</h3>
            <p v-if="ticket.admin_reply" class="ticket-card-reply"><span>{{ t('accountSupport.latestReply') }}</span>{{ ticket.admin_reply }}</p>
            <p v-else class="ticket-card-meta">{{ ticket.order_no ? t('accountSupport.linkedOrder', { orderNo: ticket.order_no }) : t('accountSupport.noOrder') }} · {{ t('accountSupport.priorityMeta', { priority: priorityLabel(ticket.priority) }) }}</p>
          </div>
          <div class="ticket-card-side"><time :datetime="ticket.updated_at || ticket.created_at || undefined">{{ formatDate(ticket.updated_at || ticket.created_at, 'long') }}</time><button class="ticket-open-button" type="button" :aria-expanded="selectedTicketId === ticket.id" :aria-controls="selectedTicketId === ticket.id ? 'support-ticket-detail' : undefined" @click="openTicket(ticket.id)">{{ selectedTicketId === ticket.id ? t('accountSupport.close') : t('accountSupport.open') }} <UIcon :name="selectedTicketId === ticket.id ? 'i-lucide-chevron-up' : 'i-lucide-arrow-up-right'" /></button></div>
        </article>
      </section>

      <section v-if="selectedTicketId" id="support-ticket-detail" ref="detailPanel" tabindex="-1" :aria-busy="isDetailLoading" class="ticket-detail" aria-live="polite">
        <div v-if="isDetailLoading && !ticketDetail" class="ticket-detail-loading"><div class="ticket-detail-loading-line wide" /><div class="ticket-detail-loading-message" /><div class="ticket-detail-loading-message short" /></div>
        <div v-else-if="!ticketDetail" class="ticket-detail-error" role="alert"><UIcon name="i-lucide-circle-alert" /><div><strong>{{ t('accountSupport.openErrorTitle') }}</strong><span>{{ detailError }}</span></div><button class="outline-button" type="button" :disabled="!!retrySeconds.read" @click="loadDetail">{{ t('accountSupport.tryAgain') }}</button></div>
        <template v-else-if="ticketDetail">
          <header class="ticket-detail-header">
            <div><p class="panel-kicker">{{ t('accountSupport.requestNumber', { number: String(ticketDetail.id).padStart(5, '0') }) }}</p><h2>{{ ticketDetail.subject }}</h2><p>{{ serviceTypeLabel(ticketDetail.service_type) }} <span v-if="ticketDetail.order_no">{{ t('accountSupport.orderMeta', { orderNo: ticketDetail.order_no }) }}</span> · {{ t('accountSupport.priorityMeta', { priority: priorityLabel(ticketDetail.priority) }) }}</p></div>
            <div class="ticket-detail-actions"><span class="ticket-status" :class="`tone-${ticketStatusTone(ticketDetail.status)}`">{{ ticketStatusLabel(ticketDetail.status) }}</span><button v-if="!selectedTicketIsClosed" class="text-button text-button-danger" type="button" :disabled="ticketActionsDisabled || !!retrySeconds.close" @click="closeTicket"><UIcon :name="isClosingTicket ? 'i-lucide-loader-circle' : 'i-lucide-circle-x'" :class="{ 'is-spinning': isClosingTicket }" /> {{ isClosingTicket ? t('accountSupport.closing') : t('accountSupport.closeRequest') }}</button></div>
          </header>
          <div v-if="detailError" class="ticket-inline-error" role="alert">
            <UIcon name="i-lucide-circle-alert" /> {{ detailError }}
            <button class="outline-button" type="button" :disabled="isDetailLoading || !!retrySeconds.read" @click="loadDetail">{{ t('accountSupport.tryAgain') }}</button>
          </div>
          <p v-if="closeError || historyError" class="ticket-inline-error" role="alert">{{ closeError || historyError }}</p>
          <p v-if="retrySeconds.close" class="ticket-inline-error" role="status">{{ t('accountSupport.retryAfter', { seconds: retrySeconds.close }) }}</p>
          <div class="ticket-conversation">
            <p v-if="attachmentError" class="ticket-inline-error" role="alert">{{ attachmentError }}</p>
            <button v-if="canLoadEarlierMessages" class="load-earlier-button" type="button" :disabled="isLoadingEarlierMessages || isDetailLoading || !!retrySeconds.read" @click="loadEarlierMessages"><UIcon :name="isLoadingEarlierMessages ? 'i-lucide-loader-circle' : 'i-lucide-history'" :class="{ 'is-spinning': isLoadingEarlierMessages }" /> {{ isLoadingEarlierMessages ? t('accountSupport.loading') : t('accountSupport.loadEarlier') }}</button>
            <article v-for="message in ticketTimeline" :key="message.id" class="ticket-message" :class="message.sender_type === 'ADMIN' ? 'from-support' : 'from-customer'">
              <div class="ticket-message-meta"><span>{{ message.sender_type === 'ADMIN' ? t('accountSupport.supportSender') : message.id === 0 ? t('accountSupport.openedByYou') : t('accountSupport.you') }}</span><time :datetime="message.created_at || undefined">{{ formatDate(message.created_at, 'long') }}</time></div>
              <p v-if="message.content">{{ message.content }}</p>
              <ul v-if="message.attachments.length" class="ticket-attachments">
                <li v-for="attachment in message.attachments" :key="attachment.id">
                  <button type="button" :aria-label="t('accountSupport.downloadAttachment', { name: attachment.file_name })" :disabled="downloadingAttachmentIds.has(attachment.id) || !!retrySeconds.read" @click="downloadAttachment(ticketDetail.id, attachment)">
                    <UIcon name="i-lucide-paperclip" /><span>{{ attachment.file_name }}</span><small>{{ formatBytes(attachment.size_bytes) }}</small>
                    <UIcon :name="downloadingAttachmentIds.has(attachment.id) ? 'i-lucide-loader-circle' : 'i-lucide-download'" :class="{ 'is-spinning': downloadingAttachmentIds.has(attachment.id) }" />
                  </button>
                </li>
              </ul>
            </article>
          </div>
          <div v-if="selectedTicketIsClosed" class="ticket-closed-note"><UIcon name="i-lucide-circle-check-big" /><div><strong>{{ t('accountSupport.closedTitle') }}</strong><span>{{ t('accountSupport.closedCopy') }}</span></div></div>
          <form v-else class="ticket-composer" @submit.prevent="sendMessage">
            <label class="ticket-composer-label" for="ticket-reply">{{ t('accountSupport.replyLabel') }}</label>
            <textarea id="ticket-reply" v-model="messageDraft" rows="4" maxlength="5000" :placeholder="t('accountSupport.replyPlaceholder')" :disabled="ticketActionsDisabled" />
            <div class="ticket-composer-bottom"><div><input ref="messageFileInput" class="visually-hidden" type="file" multiple :accept="supportTicketAttachmentAccept" :disabled="ticketActionsDisabled" @change="onMessageFilesChange"><button class="attach-button" type="button" :disabled="ticketActionsDisabled" @click="messageFileInput?.click()"><UIcon name="i-lucide-paperclip" /> {{ t('accountSupport.attachFiles') }}</button><span>{{ messageDraft.trim().length }}/5000</span></div><button class="store-button" type="submit" :disabled="ticketActionsDisabled || !!retrySeconds.reply || (!messageDraft.trim() && !messageFiles.length)"><UIcon :name="isSendingMessage ? 'i-lucide-loader-circle' : 'i-lucide-send'" :class="{ 'is-spinning': isSendingMessage }" /> {{ isSendingMessage ? t('accountSupport.sending') : t('accountSupport.sendReply') }}</button></div>
            <ul v-if="messageFiles.length" class="ticket-file-queue"><li v-for="(file, index) in messageFiles" :key="`${file.name}-${file.lastModified}-${index}`"><UIcon name="i-lucide-file" /><span>{{ file.name }}</span><small>{{ formatBytes(file.size) }}</small><button type="button" :disabled="ticketActionsDisabled" :aria-label="t('accountSupport.removeFile', { name: file.name })" @click="removeMessageFile(index)"><UIcon name="i-lucide-x" /></button></li></ul>
            <p class="support-attachment-hint">{{ t('accountSupport.attachmentFormats') }}</p>
            <p v-if="retrySeconds.reply" role="status">{{ t('accountSupport.retryAfter', { seconds: retrySeconds.reply }) }}</p>
            <p v-if="messageError" class="ticket-form-error" role="alert"><UIcon name="i-lucide-circle-alert" /> {{ messageError }}</p>
          </form>
        </template>
      </section>
      <nav v-if="tickets.length && totalPages > 1" class="tickets-pagination" :aria-label="t('accountSupport.pagination')"><button type="button" :disabled="page <= 1 || !!retrySeconds.read" @click="changePage(page - 1)"><UIcon name="i-lucide-arrow-left" /> {{ t('accountSupport.newer') }}</button><span>{{ t('accountSupport.page', { page: pageLabel }) }}</span><button type="button" :disabled="page >= totalPages || !!retrySeconds.read" @click="changePage(page + 1)">{{ t('accountSupport.older') }} <UIcon name="i-lucide-arrow-right" /></button></nav>
    </template>
  </CustomerAccountShell>
</template>

<style scoped>

.support-order-picker { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: end; gap: 8px 12px; }
.support-order-picker > small { grid-column: 1 / -1; }
.support-attachment-hint { margin: 10px 0 0; color: var(--store-muted); font-size: 11px; }
#support-ticket-detail { scroll-margin-top: 100px; }
@media (max-width: 460px) {
  .support-order-picker { grid-template-columns: minmax(0, 1fr); }
  .support-order-picker button { justify-self: start; }
}
.tickets-loading { display: grid; gap: 13px; }
.tickets-loading-toolbar, .tickets-loading-card, .ticket-detail-loading-line, .ticket-detail-loading-message { position: relative; overflow: hidden; background: #eee9e5; }
.tickets-loading-toolbar { min-height: 144px; }
.tickets-loading-card { min-height: 125px; }
.tickets-loading-toolbar::after, .tickets-loading-card::after, .ticket-detail-loading-line::after, .ticket-detail-loading-message::after { position: absolute; inset: 0; content: ''; background: linear-gradient(100deg, transparent 15%, rgba(255,255,255,.68) 49%, transparent 82%); animation: shimmer 1.55s infinite; transform: translateX(-100%); }

.tickets-toolbar { display: flex; align-items: flex-end; justify-content: space-between; gap: 22px; margin-bottom: 18px; padding: 26px 25px 24px; background: var(--store-linen); }
.tickets-toolbar h2, .ticket-create-heading h2, .tickets-empty h2, .ticket-detail-header h2 { margin: 5px 0 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(26px, 3vw, 38px); font-weight: 500; letter-spacing: -.035em; line-height: 1.04; }
.tickets-toolbar p:not(.store-eyebrow) { max-width: 590px; margin: 11px 0 0; color: var(--store-muted); font-size: 12px; line-height: 1.6; }
.tickets-toolbar-actions { display: flex; align-items: center; gap: 10px; flex-shrink: 0; }
.refresh-button, .outline-button, .text-button, .attach-button, .load-earlier-button, .ticket-open-button, .tickets-pagination button { display: inline-flex; align-items: center; justify-content: center; gap: 7px; border: 0; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; transition: color .2s ease, background .2s ease, border-color .2s ease; }
.refresh-button { min-height: 42px; padding: 0 12px; color: var(--store-ink); background: transparent; }
.refresh-button:hover:not(:disabled), .text-button:hover:not(:disabled), .attach-button:hover:not(:disabled), .ticket-open-button:hover, .load-earlier-button:hover:not(:disabled), .tickets-pagination button:hover:not(:disabled) { color: var(--store-wine); }
.refresh-button .iconify, .store-button .iconify, .ticket-open-button .iconify { width: 14px; height: 14px; }
.ticket-create-button { min-height: 42px; }

.ticket-create-panel { margin-bottom: 18px; padding: 28px 25px 25px; border: 1px solid var(--store-line); background: #fffdfb; }
.ticket-create-heading { display: grid; grid-template-columns: minmax(0, 1fr) minmax(220px, .58fr); align-items: end; gap: 28px; padding-bottom: 23px; border-bottom: 1px solid var(--store-line); }
.ticket-create-heading > p { max-width: 330px; margin: 0; color: var(--store-muted); font-size: 12px; line-height: 1.6; }
.panel-kicker { margin: 0; color: var(--store-plum); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .11em; text-transform: uppercase; }
.ticket-form { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 18px; padding-top: 23px; }
.ticket-field { display: flex; flex-direction: column; gap: 8px; color: var(--store-ink); font-size: 11px; font-weight: 600; }
.ticket-field-wide { grid-column: 1 / -1; }
.ticket-field > span { display: flex; justify-content: space-between; gap: 12px; }
.ticket-field em, .ticket-field small { color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 8px; font-style: normal; font-weight: 400; letter-spacing: .04em; line-height: 1.5; }
.ticket-field input, .ticket-field select, .ticket-field textarea, .ticket-composer textarea { width: 100%; box-sizing: border-box; border: 1px solid rgba(36,29,33,.2); border-radius: 0; outline: 0; color: var(--store-ink); background: rgba(255,255,255,.86); font: inherit; font-size: 12px; transition: border-color .2s ease, box-shadow .2s ease; }
.ticket-field input, .ticket-field select { min-height: 43px; padding: 0 11px; }
.ticket-field textarea, .ticket-composer textarea { min-height: 110px; padding: 11px; resize: vertical; line-height: 1.55; }
.ticket-field input:focus, .ticket-field select:focus, .ticket-field textarea:focus, .ticket-composer textarea:focus { border-color: var(--store-wine); box-shadow: 0 0 0 3px rgba(154,64,85,.1); }
.ticket-form-actions { display: flex; align-items: center; justify-content: flex-end; gap: 14px; padding-top: 3px; }
.text-button { min-height: 39px; padding: 0; color: var(--store-muted); background: transparent; }
.text-button-danger { color: #a33e4a; }
.ticket-form-error, .ticket-inline-error { display: flex; align-items: flex-start; gap: 8px; color: #9d3f4b; font-size: 11px; line-height: 1.5; }
.ticket-form-error { grid-column: 1 / -1; margin: -4px 0 0; }
.review-candidates { display: grid; gap: 8px; margin: 0; padding: 0; list-style: none; }
.review-candidates li { display: flex; align-items: center; justify-content: space-between; gap: 12px; overflow-wrap: anywhere; }
.ticket-form-error .iconify, .ticket-inline-error .iconify { width: 15px; height: 15px; flex: 0 0 auto; }

.ticket-filters { display: flex; align-items: center; gap: 22px; overflow-x: auto; margin-bottom: 14px; border-bottom: 1px solid var(--store-line); }
.ticket-filters button { position: relative; flex: 0 0 auto; padding: 0 0 12px; border: 0; color: var(--store-muted); background: transparent; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; }
.ticket-filters button::after { position: absolute; right: 0; bottom: -1px; left: 0; height: 2px; content: ''; background: transparent; }
.ticket-filters button:hover, .ticket-filters button.active { color: var(--store-ink); }
.ticket-filters button.active::after { background: var(--store-wine); }
</style>

<style scoped>
.ticket-list { display: grid; gap: 10px; }
.ticket-card { display: grid; grid-template-columns: 38px minmax(0, 1fr) minmax(130px, .36fr); gap: 16px; align-items: start; padding: 19px 20px; border: 1px solid var(--store-line); background: rgba(255,255,255,.58); transition: border-color .2s ease, background .2s ease; }
.ticket-card:hover, .ticket-card.is-selected { border-color: rgba(154,64,85,.44); background: #fffdfb; }
.ticket-card-index { color: var(--store-blush); font-family: 'Playfair Display', Georgia, serif; font-size: 29px; line-height: .9; }
.ticket-card-topline { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.ticket-service, .ticket-status { display: inline-flex; align-items: center; gap: 6px; font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .07em; text-transform: uppercase; }
.ticket-service { color: var(--store-muted); }
.ticket-service .iconify { width: 13px; height: 13px; color: var(--store-wine); }
.ticket-status { padding: 5px 7px; border: 1px solid currentColor; }
.tone-warm { color: #98663d; background: #fbf1e5; }
.tone-accent { color: #596c82; background: #edf2f7; }
.tone-success { color: #4e654d; background: #edf2e7; }
.tone-muted { color: var(--store-muted); background: #efebea; }
.ticket-card h3 { margin: 13px 0 7px; color: var(--store-ink); font-family: 'Playfair Display', Georgia, serif; font-size: 21px; font-weight: 500; letter-spacing: -.025em; line-height: 1.1; }
.ticket-card-meta, .ticket-card-reply { overflow: hidden; margin: 0; color: var(--store-muted); font-size: 11px; line-height: 1.5; text-overflow: ellipsis; white-space: nowrap; }
.ticket-card-reply span { margin-right: 7px; color: var(--store-plum); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .05em; text-transform: uppercase; }
.ticket-card-side { display: flex; align-items: flex-end; flex-direction: column; gap: 24px; }
.ticket-card-side time { color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .04em; text-align: right; }
.ticket-open-button { padding: 0; color: var(--store-ink); background: transparent; }

.tickets-empty { min-height: 255px; display: flex; align-items: center; gap: 24px; padding: 28px; border: 1px dashed var(--store-line); background: rgba(241,232,231,.34); }
.empty-ticket-mark { color: var(--store-blush); font-family: 'Playfair Display', Georgia, serif; font-size: 70px; line-height: 1; }
.tickets-empty p:not(.panel-kicker) { max-width: 470px; margin: 10px 0 19px; color: var(--store-muted); font-size: 12px; line-height: 1.6; }
.outline-button { min-height: 40px; padding: 0 12px; border: 1px solid var(--store-ink); color: var(--store-ink); background: transparent; }
.outline-button:hover:not(:disabled) { color: #fff; background: var(--store-ink); }

.ticket-detail { margin-top: 16px; border: 1px solid var(--store-line); background: #fffdfb; }
.ticket-detail-loading { display: grid; gap: 17px; padding: 26px; }
.ticket-detail-loading-line { width: 65%; height: 30px; }
.ticket-detail-loading-line.wide { width: 75%; }
.ticket-detail-loading-message { width: 68%; height: 100px; }
.ticket-detail-loading-message.short { width: 52%; justify-self: end; }
.ticket-detail-header { display: flex; align-items: flex-start; justify-content: space-between; gap: 20px; padding: 26px 25px 23px; border-bottom: 1px solid var(--store-line); background: var(--store-linen); }
.ticket-detail-header h2 { font-size: clamp(25px, 3vw, 35px); }
.ticket-detail-header p:not(.panel-kicker) { margin: 10px 0 0; color: var(--store-muted); font-size: 11px; }
.ticket-detail-actions { display: flex; align-items: flex-end; flex-direction: column; gap: 13px; flex: 0 0 auto; }
.ticket-detail-actions .text-button .iconify { width: 14px; height: 14px; }
.ticket-inline-error { margin: 16px 25px 0; }
.ticket-detail-error { min-height: 180px; display: flex; align-items: center; justify-content: center; gap: 15px; padding: 25px; color: #9d3f4b; text-align: left; }
.ticket-detail-error > .iconify { width: 25px; height: 25px; }
.ticket-detail-error div { display: flex; flex-direction: column; gap: 4px; }
.ticket-detail-error strong { color: var(--store-ink); font-size: 13px; }
.ticket-detail-error span { max-width: 390px; font-size: 11px; line-height: 1.5; }
.ticket-conversation { display: grid; gap: 15px; padding: 24px 25px; }
.load-earlier-button { justify-self: center; min-height: 34px; padding: 0 10px; color: var(--store-muted); background: transparent; }
.load-earlier-button .iconify { width: 13px; height: 13px; }
.ticket-message { max-width: min(83%, 700px); padding: 15px 16px; border: 1px solid var(--store-line); }
.ticket-message.from-customer { justify-self: end; border-color: rgba(154,64,85,.25); background: #f9eeee; }
.ticket-message.from-support { justify-self: start; background: #fff; }
.ticket-message-meta { display: flex; justify-content: space-between; gap: 22px; margin-bottom: 9px; color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .06em; text-transform: uppercase; }
.ticket-message.from-support .ticket-message-meta span { color: var(--store-wine); }
.ticket-message p { margin: 0; color: var(--store-ink); font-size: 12px; line-height: 1.65; white-space: pre-wrap; }
</style>

<style scoped>
.ticket-attachments, .ticket-file-queue { display: grid; gap: 7px; margin: 12px 0 0; padding: 0; list-style: none; }
.ticket-attachments button, .ticket-file-queue li { display: grid; grid-template-columns: 15px minmax(0, 1fr) auto 15px; align-items: center; gap: 7px; min-height: 31px; padding: 0 8px; color: var(--store-ink); border: 1px solid rgba(36,29,33,.12); background: rgba(255,255,255,.55); font-size: 10px; }
.ticket-attachments button { width: 100%; text-align: left; cursor: pointer; }
.ticket-attachments button:enabled:hover { border-color: var(--store-wine); color: var(--store-wine); }
.ticket-attachments button:disabled { cursor: default; opacity: .65; }
.ticket-attachments .iconify, .ticket-file-queue .iconify { width: 13px; height: 13px; }
.ticket-attachments span, .ticket-file-queue span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.ticket-attachments small, .ticket-file-queue small { color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 8px; }
.ticket-closed-note { display: flex; align-items: flex-start; gap: 11px; margin: 0 25px 25px; padding: 15px; color: #4e654d; border: 1px solid #b8c9ad; background: #edf2e7; }
.ticket-closed-note > .iconify { width: 18px; height: 18px; flex: 0 0 auto; }
.ticket-closed-note div { display: flex; flex-direction: column; gap: 3px; }
.ticket-closed-note strong { font-size: 11px; }
.ticket-closed-note span { font-size: 11px; line-height: 1.5; }
.ticket-composer { padding: 21px 25px 25px; border-top: 1px solid var(--store-line); }
.ticket-composer-label { display: block; margin-bottom: 9px; color: var(--store-ink); font-size: 11px; font-weight: 600; }
.ticket-composer textarea { min-height: 105px; }
.ticket-composer-bottom { display: flex; align-items: center; justify-content: space-between; gap: 14px; margin-top: 10px; }
.ticket-composer-bottom > div { display: flex; align-items: center; gap: 12px; }
.ticket-composer-bottom > div > span { color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 8px; }
.attach-button { min-height: 35px; padding: 0; color: var(--store-muted); background: transparent; }
.attach-button .iconify { width: 14px; height: 14px; }
.ticket-file-queue li { grid-template-columns: 15px minmax(0, 1fr) auto 22px; }
.ticket-file-queue button { display: inline-flex; align-items: center; justify-content: center; width: 22px; height: 22px; padding: 0; border: 0; color: var(--store-muted); background: transparent; cursor: pointer; }
.ticket-file-queue button:hover:not(:disabled) { color: #9d3f4b; }
.visually-hidden { position: absolute; width: 1px; height: 1px; overflow: hidden; clip: rect(0 0 0 0); clip-path: inset(50%); white-space: nowrap; }
.tickets-pagination { display: flex; align-items: center; justify-content: space-between; gap: 15px; margin-top: 24px; padding-top: 16px; border-top: 1px solid var(--store-line); }
.tickets-pagination button { padding: 0; color: var(--store-ink); background: transparent; }
.tickets-pagination button .iconify { width: 14px; height: 14px; }
.tickets-pagination span { color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .1em; text-transform: uppercase; }
.tickets-pagination button:disabled, .refresh-button:disabled, .store-button:disabled, .text-button:disabled, .outline-button:disabled, .attach-button:disabled, .load-earlier-button:disabled, .ticket-file-queue button:disabled { cursor: not-allowed; opacity: .45; }
.is-spinning { animation: spin 1s linear infinite; }
@keyframes shimmer { to { transform: translateX(100%); } }
@keyframes spin { to { transform: rotate(360deg); } }

@media (max-width: 760px) {
  .tickets-toolbar, .ticket-detail-header { align-items: flex-start; flex-direction: column; }
  .tickets-toolbar { padding: 22px 18px 20px; }
  .tickets-toolbar-actions { width: 100%; justify-content: space-between; }
  .ticket-create-panel { padding: 22px 17px 18px; }
  .ticket-create-heading { grid-template-columns: 1fr; gap: 14px; padding-bottom: 18px; }
  .ticket-form { grid-template-columns: 1fr; gap: 15px; padding-top: 18px; }
  .ticket-field-wide { grid-column: auto; }
  .ticket-card { grid-template-columns: 30px minmax(0, 1fr); gap: 11px; padding: 16px 14px; }
  .ticket-card-side { grid-column: 2; align-items: center; flex-direction: row; justify-content: space-between; gap: 11px; }
  .ticket-card-side time { text-align: left; }
  .ticket-card h3 { font-size: 19px; }
  .tickets-empty { align-items: flex-start; flex-direction: column; padding: 24px 18px; }
  .empty-ticket-mark { font-size: 54px; }
  .ticket-detail-header { padding: 22px 17px 18px; }
  .ticket-detail-actions { width: 100%; align-items: center; flex-direction: row; justify-content: space-between; }
  .ticket-conversation, .ticket-composer { padding-right: 17px; padding-left: 17px; }
  .ticket-message { max-width: 91%; }
  .ticket-closed-note { margin-right: 17px; margin-left: 17px; }
}
@media (max-width: 460px) {
  .tickets-toolbar-actions { align-items: stretch; flex-direction: column-reverse; }
  .tickets-toolbar-actions > * { width: 100%; }
  .ticket-card-topline { align-items: flex-start; flex-direction: column; }
  .ticket-card-reply { white-space: normal; }
  .ticket-composer-bottom { align-items: flex-start; flex-direction: column; }
  .ticket-composer-bottom .store-button { width: 100%; }
  .ticket-detail-error { align-items: flex-start; flex-direction: column; }
}
@media (prefers-reduced-motion: reduce) {
  .tickets-loading-toolbar::after, .tickets-loading-card::after, .ticket-detail-loading-line::after, .ticket-detail-loading-message::after, .is-spinning { animation: none; }
  .ticket-card, .refresh-button, .outline-button, .text-button, .attach-button { transition: none; }
}
</style>
