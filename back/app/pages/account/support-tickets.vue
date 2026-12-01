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
</script>

<template>
  <CustomerAccountShell eyebrow="Private care" title="Support requests" intro="Create requests, follow replies, and keep every conversation in one place." :profile="profile">
    <div v-if="isLoading" class="loading-block" aria-live="polite"><div class="skeleton toolbar" /><div v-for="index in 4" :key="index" class="skeleton card" /></div>
    <template v-else>
      <p v-if="retrySeconds.read" role="status">{{ t('accountSupport.retryAfter', { seconds: retrySeconds.read }) }}</p>
      <div v-if="requestError" class="notice" role="status"><UIcon name="i-lucide-info" /><span>{{ requestError }}</span><button type="button" :disabled="!!retrySeconds.read" @click="refreshSupport">Refresh</button></div>
      <section class="toolbar">
        <div><p class="kicker">Conversations</p><h2>{{ resultLabel }}</h2><p>Filter by status or open a request to continue the conversation.</p></div>
        <div class="toolbar-actions">
          <button class="text-action" type="button" :disabled="isRefreshing || !!retrySeconds.read" @click="refreshSupport"><UIcon :name="isRefreshing ? 'i-lucide-loader-circle' : 'i-lucide-refresh-cw'" :class="{ spin: isRefreshing }" />Refresh</button>
          <button class="primary-action" type="button" @click="isCreateFormOpen ? closeCreateForm() : openCreateForm()"><UIcon :name="isCreateFormOpen ? 'i-lucide-x' : 'i-lucide-message-square-plus'" />{{ isCreateFormOpen ? 'Cancel request' : 'Start request' }}</button>
        </div>
      </section>

      <section v-if="isCreateFormOpen" class="create-panel">
        <div class="create-heading"><div><p class="kicker">New request</p><h2>Describe what you need</h2></div><p>Pre-sales questions and after-sales requests use the same private thread.</p></div>
        <form class="record-form" @submit.prevent="createTicket()">
          <label><span>Help type</span><select v-model="ticketForm.serviceType" :disabled="isCreating"><option v-for="value in serviceOptions" :key="value" :value="value">{{ serviceTypeLabel(value) }}</option></select></label>
          <label><span>Priority</span><select v-model="ticketForm.priority" :disabled="isCreating"><option v-for="value in priorityOptions" :key="value" :value="value">{{ priorityLabel(value) }}</option></select></label>
          <div v-if="ticketForm.serviceType === 'AFTER_SALES'" class="support-order-picker span-two">
            <label>
              <span>{{ t('accountSupport.searchOrder') }}</span>
              <input v-model="orderSearch" type="search" autocomplete="off" :placeholder="t('accountSupport.searchOrderPlaceholder')" :disabled="isCreating" @keydown.enter.prevent="searchOrder">
            </label>
            <button class="outline-action" type="button" :disabled="isCreating || isSearchingOrder || !orderSearch.trim() || !!retrySeconds.read" @click="searchOrder">{{ t(isSearchingOrder ? 'accountSupport.loading' : 'accountSupport.findExactOrder') }}</button>
            <label>
              <span>{{ t('accountSupport.orderLabel') }} <small>{{ t('accountSupport.orderRequired') }}</small></span>
              <select v-model="ticketForm.orderNo" :disabled="isCreating || isVerifyingOrder">
                <option value="">{{ t('accountSupport.selectOrder') }}</option>
                <option v-for="orderNo in availableOrderOptions" :key="orderNo" :value="orderNo">{{ orderNo }}</option>
              </select>
            </label>
            <button v-if="hasMoreOrders" class="outline-action" type="button" :disabled="isLoadingOrders || isCreating || !!retrySeconds.read" @click="loadMoreOrders">{{ t(isLoadingOrders ? 'accountSupport.loading' : 'accountSupport.loadMoreOrders') }}</button>
            <small v-if="!isLoadingOrders && !availableOrderOptions.length">{{ t(orderSearch.trim() ? 'accountSupport.noMatchingOrders' : 'accountSupport.noOrders') }}</small>
            <small v-if="orderError" role="alert">{{ orderError }}</small>
          </div>
          <label class="span-two"><span>Subject <small>{{ ticketForm.subject.trim().length }}/120</small></span><input v-model="ticketForm.subject" :disabled="isCreating" type="text" maxlength="120" autocomplete="off"></label>
          <label class="span-two"><span>Message <small>{{ ticketForm.content.trim().length }}/5000</small></span><textarea v-model="ticketForm.content" :disabled="isCreating" rows="5" maxlength="5000" /></label>
          <div v-if="createError" class="inline-error span-two" role="alert"><UIcon name="i-lucide-circle-alert" />{{ createError }}</div>
          <ul v-if="createReview?.candidates.length" class="span-two review-candidates" :aria-label="t('accountSupport.requestList')">
            <li v-for="candidate in createReview.candidates" :key="candidate.id">
              <span>{{ t('accountSupport.requestNumber', { number: candidate.id }) }} · {{ candidate.subject }} · {{ ticketStatusLabel(candidate.status) }} · {{ formatDate(candidate.created_at, 'long') }}</span>
              <button class="open-button" type="button" :aria-expanded="selectedTicketId === candidate.id" @click="openTicket(candidate.id, true)">
                {{ t(selectedTicketId === candidate.id ? 'accountSupport.close' : 'accountSupport.open') }}
              </button>
            </li>
          </ul>
          <p v-if="retrySeconds.create" class="span-two" role="status">{{ t('accountSupport.retryAfter', { seconds: retrySeconds.create }) }}</p>
          <div class="form-actions span-two">
            <button class="ghost-action" type="button" :disabled="isCreating" @click="closeCreateForm">Cancel</button>
            <button v-if="createReview" class="primary-action" type="button" :disabled="isCreating || isVerifyingOrder || !!retrySeconds.create" @click="createTicket(true)">
              <UIcon name="i-lucide-message-square-plus" /> {{ t('accountSupport.newRequest') }}
            </button>
            <button v-else class="primary-action" type="submit" :disabled="isCreating || isVerifyingOrder || !!retrySeconds.create">
              <UIcon :name="isCreating ? 'i-lucide-loader-circle' : 'i-lucide-send'" :class="{ spin: isCreating }" />{{ isCreating ? 'Sending…' : 'Send request' }}
            </button>
          </div>
        </form>
      </section>

      <nav :aria-busy="isRefreshing" class="filters" aria-label="Filter requests"><button v-for="filter in statusFilterOptions" :key="filter.value" type="button" :class="{ active: activeFilter === filter.value }" :disabled="!!retrySeconds.read" :aria-pressed="activeFilter === filter.value" @click="setFilter(filter.value)">{{ filter.label }}</button></nav>
      <section v-if="!tickets.length && !isRefreshing" class="empty-state">
        <span aria-hidden="true">05</span><div><p class="kicker">{{ activeFilter === 'ALL' ? 'No requests' : 'No matching requests' }}</p><h2>Nothing here yet</h2><p>{{ activeFilter === 'ALL' ? 'Create a request and our care team will reply in this thread.' : 'Try another status or view all requests.' }}</p></div>
        <button v-if="activeFilter === 'ALL'" class="primary-action" type="button" @click="openCreateForm()"><UIcon name="i-lucide-message-square-plus" />Start request</button>
        <button v-else class="outline-action" type="button" @click="setFilter('ALL')">View all</button>
      </section>

      <section v-else class="ticket-list">
        <article v-for="ticket in tickets" :key="ticket.id" class="ticket-card" :class="{ selected: selectedTicketId === ticket.id }">
          <div class="ticket-index">{{ String(ticket.id).padStart(2, '0') }}</div>
          <div class="ticket-main">
            <div class="ticket-topline"><span class="service"><UIcon :name="ticket.service_type === 'AFTER_SALES' ? 'i-lucide-package-search' : 'i-lucide-sparkles'" />{{ serviceTypeLabel(ticket.service_type) }}</span><span class="status-pill" :class="`tone-${ticketStatusTone(ticket.status)}`">{{ ticketStatusLabel(ticket.status) }}</span></div>
            <h3>{{ ticket.subject }}</h3>
            <p v-if="ticket.admin_reply" class="reply"><span>Latest reply</span>{{ ticket.admin_reply }}</p>
            <p v-else class="meta">{{ ticket.order_no ? `Order ${ticket.order_no}` : 'No linked order' }} · Priority: {{ priorityLabel(ticket.priority) }}</p>
          </div>
          <div class="ticket-side"><time :datetime="ticket.updated_at || ticket.created_at || undefined">{{ formatDate(ticket.updated_at || ticket.created_at, 'long') }}</time><button type="button" class="open-button" :aria-expanded="selectedTicketId === ticket.id" :aria-controls="selectedTicketId === ticket.id ? 'support-ticket-detail' : undefined" @click="openTicket(ticket.id)">{{ selectedTicketId === ticket.id ? 'Close' : 'Open' }}<UIcon :name="selectedTicketId === ticket.id ? 'i-lucide-chevron-up' : 'i-lucide-arrow-up-right'" /></button></div>
        </article>
      </section>

      <section v-if="selectedTicketId" id="support-ticket-detail" ref="detailPanel" tabindex="-1" :aria-busy="isDetailLoading" class="detail" aria-live="polite">
        <div v-if="isDetailLoading && !ticketDetail" class="detail-loading"><div class="skeleton line" /><div class="skeleton message" /><div class="skeleton message short" /></div>
        <div v-else-if="!ticketDetail" class="detail-error" role="alert"><UIcon name="i-lucide-circle-alert" /><div><strong>Request unavailable</strong><span>{{ detailError }}</span></div><button class="outline-action" type="button" :disabled="!!retrySeconds.read" @click="loadDetail">Try again</button></div>
        <template v-else-if="ticketDetail">
          <header class="detail-header"><div><p class="kicker">Request {{ String(ticketDetail.id).padStart(5, '0') }}</p><h2>{{ ticketDetail.subject }}</h2><p>{{ serviceTypeLabel(ticketDetail.service_type) }}<span v-if="ticketDetail.order_no"> · Order {{ ticketDetail.order_no }}</span> · Priority: {{ priorityLabel(ticketDetail.priority) }}</p></div><div class="detail-actions"><span class="status-pill" :class="`tone-${ticketStatusTone(ticketDetail.status)}`">{{ ticketStatusLabel(ticketDetail.status) }}</span><button v-if="!selectedTicketIsClosed" class="text-action danger" type="button" :disabled="ticketActionsDisabled || !!retrySeconds.close" @click="closeTicket"><UIcon :name="isClosingTicket ? 'i-lucide-loader-circle' : 'i-lucide-circle-x'" :class="{ spin: isClosingTicket }" />{{ isClosingTicket ? 'Closing…' : 'Close request' }}</button></div></header>
          <div v-if="detailError" class="inline-error detail-inline" role="alert">
            <UIcon name="i-lucide-circle-alert" /> {{ detailError }}
            <button class="outline-action" type="button" :disabled="isDetailLoading || !!retrySeconds.read" @click="loadDetail">{{ t('accountSupport.tryAgain') }}</button>
          </div>
          <p v-if="closeError || historyError" class="inline-error detail-inline" role="alert">{{ closeError || historyError }}</p>
          <p v-if="retrySeconds.close" class="inline-error detail-inline" role="status">{{ t('accountSupport.retryAfter', { seconds: retrySeconds.close }) }}</p>
          <div class="conversation">
            <p v-if="attachmentError" class="inline-error detail-inline" role="alert">{{ attachmentError }}</p>
            <button v-if="canLoadEarlierMessages" class="load-earlier" type="button" :disabled="isLoadingEarlierMessages || isDetailLoading || !!retrySeconds.read" @click="loadEarlierMessages"><UIcon :name="isLoadingEarlierMessages ? 'i-lucide-loader-circle' : 'i-lucide-history'" :class="{ spin: isLoadingEarlierMessages }" />{{ isLoadingEarlierMessages ? 'Loading…' : 'Load earlier messages' }}</button>
            <article v-for="message in ticketTimeline" :key="message.id" class="ticket-message" :class="message.sender_type === 'ADMIN' ? 'support' : 'customer'">
              <div class="message-meta"><span>{{ message.sender_type === 'ADMIN' ? 'Care team' : message.id === 0 ? 'Opened by you' : 'You' }}</span><time :datetime="message.created_at || undefined">{{ formatDate(message.created_at, 'long') }}</time></div>
              <p v-if="message.content">{{ message.content }}</p>
              <ul v-if="message.attachments.length" class="attachments">
                <li v-for="attachment in message.attachments" :key="attachment.id">
                  <button type="button" :aria-label="t('accountSupport.downloadAttachment', { name: attachment.file_name })" :disabled="downloadingAttachmentIds.has(attachment.id) || !!retrySeconds.read" @click="downloadAttachment(ticketDetail.id, attachment)">
                    <UIcon name="i-lucide-paperclip" /><span>{{ attachment.file_name }}</span><small>{{ formatBytes(attachment.size_bytes) }}</small>
                    <UIcon :name="downloadingAttachmentIds.has(attachment.id) ? 'i-lucide-loader-circle' : 'i-lucide-download'" :class="{ spin: downloadingAttachmentIds.has(attachment.id) }" />
                  </button>
                </li>
              </ul>
            </article>
          </div>
          <div v-if="selectedTicketIsClosed" class="closed-note"><UIcon name="i-lucide-circle-check-big" /><div><strong>Request closed</strong><span>Replies are no longer available.</span></div></div>
          <form v-else class="composer" @submit.prevent="sendMessage">
            <label for="ticket-reply">Reply</label>
            <textarea id="ticket-reply" v-model="messageDraft" rows="4" maxlength="5000" placeholder="Add details, measurements or delivery notes…" :disabled="ticketActionsDisabled" />
            <div class="composer-bottom">
              <div><input ref="messageFileInput" class="visually-hidden" type="file" multiple :accept="supportTicketAttachmentAccept" :disabled="ticketActionsDisabled" @change="onMessageFilesChange"><button class="attach-button" type="button" :disabled="ticketActionsDisabled" @click="messageFileInput?.click()"><UIcon name="i-lucide-paperclip" />Attach files</button><span>{{ messageDraft.trim().length }}/5000</span></div>
              <button class="primary-action" type="submit" :disabled="ticketActionsDisabled || !!retrySeconds.reply || (!messageDraft.trim() && !messageFiles.length)"><UIcon :name="isSendingMessage ? 'i-lucide-loader-circle' : 'i-lucide-send'" :class="{ spin: isSendingMessage }" />{{ isSendingMessage ? 'Sending…' : 'Send reply' }}</button>
            </div>
            <ul v-if="messageFiles.length" class="file-queue"><li v-for="(file, index) in messageFiles" :key="`${file.name}-${file.lastModified}-${index}`"><UIcon name="i-lucide-file" /><span>{{ file.name }}</span><small>{{ formatBytes(file.size) }}</small><button type="button" :disabled="ticketActionsDisabled" :aria-label="`Remove ${file.name}`" @click="removeMessageFile(index)"><UIcon name="i-lucide-x" /></button></li></ul>
            <p class="support-attachment-hint">{{ t('accountSupport.attachmentFormats') }}</p>
            <p v-if="retrySeconds.reply" role="status">{{ t('accountSupport.retryAfter', { seconds: retrySeconds.reply }) }}</p>
            <p v-if="messageError" class="inline-error" role="alert"><UIcon name="i-lucide-circle-alert" />{{ messageError }}</p>
          </form>
        </template>
      </section>

      <nav v-if="tickets.length && totalPages > 1" class="pagination" aria-label="Request pages"><button type="button" :disabled="page <= 1 || !!retrySeconds.read" @click="changePage(page - 1)"><UIcon name="i-lucide-arrow-left" />Newer</button><span>{{ pageLabel }}</span><button type="button" :disabled="page >= totalPages || !!retrySeconds.read" @click="changePage(page + 1)">Older<UIcon name="i-lucide-arrow-right" /></button></nav>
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
.loading-block { display: grid; gap: 13px; }
.skeleton { position: relative; overflow: hidden; background: #eee9e5; }
.skeleton.toolbar { min-height: 144px; }
.skeleton.card { min-height: 125px; }
.skeleton.line { width: 70%; min-height: 30px; }
.skeleton.message { width: 70%; min-height: 100px; }
.skeleton.short { width: 52%; }
.skeleton::after { position: absolute; inset: 0; background: linear-gradient(100deg, transparent 15%, rgba(255,255,255,.68) 49%, transparent 82%); transform: translateX(-100%); animation: shimmer 1.55s infinite; content: ''; }
@keyframes shimmer { to { transform: translateX(100%); } }
.notice { display: flex; align-items: center; gap: 10px; margin-bottom: 20px; padding: 12px 14px; color: var(--store-wine-dark); background: #f7e9e7; font-size: 12px; }
.notice > .iconify { width: 16px; height: 16px; color: var(--store-wine); }
.notice span { flex: 1; }
.notice button { border: 0; color: inherit; background: none; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .08em; text-transform: uppercase; }
.toolbar { display: flex; align-items: flex-end; justify-content: space-between; gap: 22px; margin-bottom: 18px; padding: 26px 25px 24px; background: var(--store-linen); }
.toolbar h2 { margin: 5px 0 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(26px, 3vw, 38px); font-weight: 500; letter-spacing: -.035em; line-height: 1.04; }
.toolbar p:not(.kicker) { max-width: 590px; margin: 11px 0 0; color: var(--store-muted); font-size: 12px; line-height: 1.6; }
.kicker { margin: 0; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .1em; text-transform: uppercase; }
.toolbar-actions { display: flex; align-items: center; gap: 10px; flex-shrink: 0; }
.primary-action { min-height: 42px; display: inline-flex; align-items: center; justify-content: center; gap: 8px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; }
.primary-action:hover:not(:disabled) { color: var(--store-ink); background: transparent; }
.primary-action:disabled, .outline-action:disabled, .text-action:disabled, .ghost-action:disabled, .attach-button:disabled, .load-earlier:disabled { cursor: not-allowed; opacity: .55; }
.outline-action { min-height: 40px; display: inline-flex; align-items: center; justify-content: center; gap: 7px; padding: 0 12px; border: 1px solid var(--store-ink); color: var(--store-ink); background: transparent; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; }
.outline-action:hover:not(:disabled) { color: #fff; background: var(--store-ink); }
.text-action { display: inline-flex; align-items: center; gap: 7px; border: 0; color: var(--store-muted); background: none; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; }
.text-action:hover:not(:disabled) { color: var(--store-wine); }
.text-action.danger:hover:not(:disabled) { color: #a33e4a; }
.ghost-action { border: 0; color: var(--store-muted); background: none; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; text-transform: uppercase; }
.ghost-action:hover:not(:disabled) { color: var(--store-wine); }
.iconify { width: 14px; height: 14px; }
.create-panel { margin-bottom: 18px; padding: 28px 25px 25px; border: 1px solid var(--store-line); background: #fffdfb; }
.create-heading { display: grid; grid-template-columns: minmax(0, 1fr) minmax(220px, .58fr); align-items: end; gap: 28px; padding-bottom: 23px; border-bottom: 1px solid var(--store-line); }
.create-heading > div:last-child { margin: 0; color: var(--store-muted); font-size: 12px; line-height: 1.6; }
.record-form { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 18px; padding-top: 23px; }
.record-form label { display: flex; flex-direction: column; gap: 8px; color: var(--store-ink); font-size: 11px; font-weight: 600; }
.record-form label > span { display: flex; justify-content: space-between; gap: 12px; }
.record-form small { color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 8px; font-style: normal; font-weight: 400; letter-spacing: .04em; }
.record-form input:not([type='checkbox']), .record-form select, .record-form textarea { width: 100%; box-sizing: border-box; border: 1px solid var(--store-line); outline: 0; color: var(--store-ink); background: rgba(255,255,255,.86); font: inherit; font-size: 12px; }
.record-form input:not([type='checkbox']), .record-form select { min-height: 43px; padding: 0 11px; }
.record-form textarea { min-height: 110px; padding: 11px; resize: vertical; line-height: 1.55; }
.record-form input:focus, .record-form select:focus, .record-form textarea:focus { border-color: var(--store-wine); box-shadow: 0 0 0 3px rgba(154,64,85,.1); }
.span-two { grid-column: 1 / -1; }
.review-candidates { display: grid; gap: 8px; margin: 0; padding: 0; list-style: none; }
.review-candidates li { display: flex; align-items: center; justify-content: space-between; gap: 12px; overflow-wrap: anywhere; }
.form-actions { display: flex; align-items: center; justify-content: flex-end; gap: 14px; }
.inline-error { display: flex; align-items: flex-start; gap: 8px; color: #9d3f4b; font-size: 11px; line-height: 1.5; }
.inline-error .iconify { width: 15px; height: 15px; flex: 0 0 auto; }
.filters { display: flex; align-items: center; gap: 22px; overflow-x: auto; margin-bottom: 14px; border-bottom: 1px solid var(--store-line); }
.filters button { position: relative; flex: 0 0 auto; padding: 0 0 12px; border: 0; color: var(--store-muted); background: transparent; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; }
.filters button::after { position: absolute; right: 0; bottom: -1px; left: 0; height: 2px; background: transparent; content: ''; }
.filters button:hover, .filters button.active { color: var(--store-ink); }
.filters button.active::after { background: var(--store-wine); }
.ticket-list { display: grid; gap: 10px; }
.ticket-card { display: grid; grid-template-columns: 38px minmax(0, 1fr) minmax(130px, .36fr); gap: 16px; align-items: start; padding: 19px 20px; border: 1px solid var(--store-line); background: rgba(255,255,255,.58); }
.ticket-card:hover, .ticket-card.selected { border-color: rgba(154,64,85,.44); background: #fffdfb; }
.ticket-index { color: var(--store-blush); font-family: 'Playfair Display', Georgia, serif; font-size: 29px; line-height: .9; }
.ticket-topline { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.service, .status-pill { display: inline-flex; align-items: center; gap: 6px; font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .07em; text-transform: uppercase; }
.service { color: var(--store-muted); }
.service .iconify { color: var(--store-wine); }
.status-pill { padding: 5px 7px; border: 1px solid currentColor; }
.tone-warm { color: #98663d; background: #fbf1e5; }
.tone-accent { color: #596c82; background: #edf2f7; }
.tone-success { color: #4e654d; background: #edf2e7; }
.tone-muted { color: var(--store-muted); background: #efebea; }
.ticket-card h3 { margin: 13px 0 7px; color: var(--store-ink); font-family: 'Playfair Display', Georgia, serif; font-size: 21px; font-weight: 500; letter-spacing: -.025em; line-height: 1.1; }
.ticket-card p { overflow: hidden; margin: 0; color: var(--store-muted); font-size: 11px; line-height: 1.5; text-overflow: ellipsis; white-space: nowrap; }
.reply span { margin-right: 7px; color: var(--store-plum); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .05em; text-transform: uppercase; }
.ticket-side { display: flex; align-items: flex-end; flex-direction: column; gap: 24px; }
.ticket-side time { color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 8px; text-align: right; }
.open-button { display: inline-flex; align-items: center; gap: 7px; border: 0; color: var(--store-ink); background: transparent; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; }
.open-button:hover { color: var(--store-wine); }
.empty-state { min-height: 255px; display: flex; align-items: center; gap: 24px; padding: 28px; border: 1px dashed var(--store-line); background: rgba(241,232,231,.34); }
.empty-state > span { color: var(--store-blush); font-family: 'Playfair Display', Georgia, serif; font-size: 70px; line-height: 1; }
.empty-state h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(26px, 3vw, 38px); font-weight: 500; }
.empty-state p:not(.kicker) { max-width: 470px; margin: 10px 0 19px; color: var(--store-muted); font-size: 12px; line-height: 1.6; }
.empty-state .primary-action, .empty-state .outline-action { flex: 0 0 auto; }
.detail { margin-top: 16px; border: 1px solid var(--store-line); background: #fffdfb; }
.detail-loading { display: grid; gap: 17px; padding: 26px; }
.detail-error { min-height: 180px; display: flex; align-items: center; justify-content: center; gap: 15px; padding: 25px; color: #9d3f4b; }
.detail-error > .iconify { width: 25px; height: 25px; }
.detail-error div { display: flex; flex-direction: column; gap: 4px; }
.detail-error strong { color: var(--store-ink); font-size: 13px; }
.detail-error span { max-width: 390px; font-size: 11px; line-height: 1.5; }
.detail-header { display: flex; align-items: flex-start; justify-content: space-between; gap: 20px; padding: 26px 25px 23px; border-bottom: 1px solid var(--store-line); background: var(--store-linen); }
.detail-header h2 { margin: 5px 0 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(25px, 3vw, 35px); font-weight: 500; }
.detail-header p:not(.kicker) { margin: 10px 0 0; color: var(--store-muted); font-size: 11px; }
.detail-actions { display: flex; align-items: flex-end; flex-direction: column; gap: 13px; flex: 0 0 auto; }
.detail-inline { margin: 16px 25px 0; }
.conversation { display: grid; gap: 15px; padding: 24px 25px; }
.load-earlier { justify-self: center; min-height: 34px; padding: 0 10px; border: 0; color: var(--store-muted); background: transparent; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; text-transform: uppercase; }
.ticket-message { max-width: min(83%, 700px); padding: 15px 16px; border: 1px solid var(--store-line); }
.ticket-message.customer { justify-self: end; border-color: rgba(154,64,85,.25); background: #f9eeee; }
.ticket-message.support { justify-self: start; background: #fff; }
.message-meta { display: flex; justify-content: space-between; gap: 22px; margin-bottom: 9px; color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .06em; text-transform: uppercase; }
.ticket-message.support .message-meta span { color: var(--store-wine); }
.ticket-message p { margin: 0; color: var(--store-ink); font-size: 12px; line-height: 1.65; white-space: pre-wrap; }
.attachments, .file-queue { display: grid; gap: 7px; margin: 12px 0 0; padding: 0; list-style: none; }
.attachments button, .file-queue li { display: grid; grid-template-columns: 15px minmax(0, 1fr) auto 15px; align-items: center; gap: 7px; min-height: 31px; padding: 0 8px; color: var(--store-ink); border: 1px solid rgba(36,29,33,.12); background: rgba(255,255,255,.55); font-size: 10px; }
.attachments button { width: 100%; text-align: left; cursor: pointer; }
.attachments button:enabled:hover { border-color: var(--store-wine); color: var(--store-wine); }
.attachments button:disabled { cursor: default; opacity: .65; }
.attachments span, .file-queue span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.attachments small, .file-queue small { color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 8px; }
.file-queue button { display: grid; place-items: center; width: 22px; height: 22px; padding: 0; border: 0; color: var(--store-muted); background: transparent; cursor: pointer; }
.file-queue button:hover:not(:disabled) { color: #9d3f4b; }
.closed-note { display: flex; align-items: flex-start; gap: 11px; margin: 0 25px 25px; padding: 15px; color: #4e654d; border: 1px solid #b8c9ad; background: #edf2e7; }
.closed-note > .iconify { width: 18px; height: 18px; flex: 0 0 auto; }
.closed-note div { display: flex; flex-direction: column; gap: 3px; }
.closed-note strong { font-size: 11px; }
.closed-note span { font-size: 11px; line-height: 1.5; }
.composer { padding: 21px 25px 25px; border-top: 1px solid var(--store-line); }
.composer label { display: block; margin-bottom: 9px; color: var(--store-ink); font-size: 11px; font-weight: 600; }
.composer textarea { width: 100%; box-sizing: border-box; min-height: 105px; padding: 11px; border: 1px solid var(--store-line); outline: 0; color: var(--store-ink); background: rgba(255,255,255,.86); font: inherit; font-size: 12px; resize: vertical; line-height: 1.55; }
.composer textarea:focus { border-color: var(--store-wine); box-shadow: 0 0 0 3px rgba(154,64,85,.1); }
.composer-bottom { display: flex; align-items: center; justify-content: space-between; gap: 14px; margin-top: 10px; }
.composer-bottom > div { display: flex; align-items: center; gap: 12px; }
.composer-bottom > div > span { color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 8px; }
.attach-button { display: inline-flex; align-items: center; gap: 7px; min-height: 35px; padding: 0; border: 0; color: var(--store-muted); background: transparent; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; text-transform: uppercase; }
.attach-button:hover:not(:disabled) { color: var(--store-wine); }
.visually-hidden { position: absolute; width: 1px; height: 1px; overflow: hidden; clip: rect(0 0 0 0); clip-path: inset(50%); white-space: nowrap; }
.pagination { display: flex; align-items: center; justify-content: space-between; gap: 15px; margin-top: 24px; padding-top: 16px; border-top: 1px solid var(--store-line); }
.pagination button { display: inline-flex; align-items: center; gap: 7px; border: 0; color: var(--store-ink); background: transparent; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; }
.pagination button:hover:not(:disabled) { color: var(--store-wine); }
.pagination span { color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .1em; text-transform: uppercase; }
.spin { animation: spin 1s linear infinite; }
@keyframes spin { to { transform: rotate(360deg); } }
.account-panel :deep(input:focus-visible), .account-panel :deep(button:focus-visible), .account-panel :deep(a:focus-visible), .composer :deep(button:focus-visible), .filters button:focus-visible { outline: 2px solid var(--store-wine); outline-offset: 2px; }
@media (max-width: 760px) { .toolbar, .detail-header { align-items: flex-start; flex-direction: column; } .toolbar-actions { width: 100%; justify-content: space-between; } .create-panel { padding: 22px 17px 18px; } .create-heading { grid-template-columns: 1fr; gap: 14px; padding-bottom: 18px; } .record-form { grid-template-columns: 1fr; gap: 15px; padding-top: 18px; } .span-two { grid-column: auto; } .ticket-card { grid-template-columns: 30px minmax(0, 1fr); gap: 11px; padding: 16px 14px; } .ticket-side { grid-column: 2; align-items: center; flex-direction: row; justify-content: space-between; gap: 11px; } .empty-state { align-items: flex-start; flex-direction: column; padding: 24px 18px; } .detail-header { padding: 22px 17px 18px; } .detail-actions { width: 100%; align-items: center; flex-direction: row; justify-content: space-between; } .conversation, .composer { padding-right: 17px; padding-left: 17px; } .ticket-message { max-width: 91%; } }
@media (max-width: 460px) { .toolbar-actions { align-items: stretch; flex-direction: column-reverse; } .toolbar-actions > * { width: 100%; } .ticket-topline { align-items: flex-start; flex-direction: column; } .reply { white-space: normal; } .composer-bottom { align-items: flex-start; flex-direction: column; } .composer-bottom .primary-action { width: 100%; } .detail-error { align-items: flex-start; flex-direction: column; } }
@media (prefers-reduced-motion: reduce) { .skeleton::after, .spin { animation: none; } }
</style>
