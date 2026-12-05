package top.foxball.shopmall.service.impl

import org.slf4j.LoggerFactory
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageRequest
import org.springframework.orm.ObjectOptimisticLockingFailureException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.web.multipart.MultipartFile
import top.foxball.shopmall.entity.jdbc.SupportServiceType
import top.foxball.shopmall.entity.jdbc.SupportTicket
import top.foxball.shopmall.entity.jdbc.SupportTicketMessage
import top.foxball.shopmall.entity.jdbc.SupportTicketMessageAttachment
import top.foxball.shopmall.entity.jdbc.SupportTicketMessageSender
import top.foxball.shopmall.entity.jdbc.SupportTicketPriority
import top.foxball.shopmall.entity.jdbc.SupportTicketStatus
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.IdempotencyConflictException
import top.foxball.shopmall.handler.OrderNotFoundException
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.handler.SupportTicketRequestInProgressException
import top.foxball.shopmall.handler.SupportTicketResultUnknownException
import top.foxball.shopmall.handler.SupportTicketStatusException
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.SupportTicketMessageAttachmentRepository
import top.foxball.shopmall.repository.SupportTicketMessageRepository
import top.foxball.shopmall.repository.SupportTicketRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.AdminSupportTicketQuery
import top.foxball.shopmall.service.CreateSupportTicketCommand
import top.foxball.shopmall.service.DownloadableFile
import top.foxball.shopmall.service.FileService
import top.foxball.shopmall.service.SendSupportTicketMessageCommand
import top.foxball.shopmall.service.SupportTicketAssignee
import top.foxball.shopmall.service.SupportTicketAssigneeException
import top.foxball.shopmall.service.SupportTicketAssignmentFilter
import top.foxball.shopmall.service.SupportTicketAttachmentView
import top.foxball.shopmall.service.SupportTicketMessageView
import top.foxball.shopmall.service.SupportTicketPageQuery
import top.foxball.shopmall.service.SupportTicketRequestProtection
import top.foxball.shopmall.service.SupportTicketService
import top.foxball.shopmall.service.SupportTicketView
import top.foxball.shopmall.service.UpdateSupportTicketCommand
import java.time.Clock
import java.time.Instant

/** [SupportTicketService] 的事务实现。 */
@Service
@Transactional(readOnly = true)
class SupportTicketServiceImpl(
    private val supportTicketRepository: SupportTicketRepository,
    private val supportTicketMessageRepository: SupportTicketMessageRepository,
    private val supportTicketMessageAttachmentRepository: SupportTicketMessageAttachmentRepository,
    private val orderRepository: OrderRepository,
    private val adminAccessService: AdminAccessService,
    private val fileService: FileService,
    private val requestProtection: SupportTicketRequestProtection,
    private val clock: Clock,
) : SupportTicketService {
    @Transactional
    override fun create(customerId: Long, command: CreateSupportTicketCommand): SupportTicketView {
        requireAuthenticatedAccountId(customerId)
        adminAccessService.requireCustomerForWrite(customerId)

        val subject = normalizeRequiredText(command.subject, SUBJECT_MAX_LENGTH, "工单主题")
        val content = normalizeRequiredText(command.content, CONTENT_MAX_LENGTH, "工单内容")
        val orderNo = normalizeOrderNo(command.orderNo)
        if (command.serviceType == SupportServiceType.AFTER_SALES && orderNo == null) {
            throw ParamErrorException("售后支持必须选择订单")
        }
        val idempotencyKey = requestProtection.normalizeIdempotencyKey(command.idempotencyKey)
        val fingerprint = requestProtection.fingerprint(
            listOf(command.serviceType.name, command.priority.name, orderNo, subject, content),
        )

        return when (
            val acquisition = requestProtection.acquire(
                operation = "create",
                actorId = customerId,
                clientKey = idempotencyKey,
                fingerprint = fingerprint,
                replayOnly = command.replayOnly,
            )
        ) {
            is SupportTicketRequestProtection.Acquisition.Completed ->
                supportTicketRepository.findByIdAndCustomerId(acquisition.resultId, customerId)?.toView()
                    ?: throw SupportTicketResultUnknownException()

            SupportTicketRequestProtection.Acquisition.Pending -> throw SupportTicketRequestInProgressException()
            is SupportTicketRequestProtection.Acquisition.Acquired -> {
                try {
                    requestProtection.requireCreateRateAllowed(customerId)
                    val order = orderNo?.let {
                        val linkedOrder = if (command.serviceType == SupportServiceType.AFTER_SALES) {
                            // Archived orders are still eligible for their owner's after-sales tickets.
                            orderRepository.lockByOrderNoAndCustomerId(it, customerId)
                        } else {
                            orderRepository.findByOrderNoAndCustomerId(it, customerId)
                        }
                        linkedOrder ?: orderRepository.findByOrderNo(it)?.let { existing ->
                            if (existing.customerId != customerId) throw ForbiddenException("只能关联自己的订单")
                            if (command.serviceType == SupportServiceType.AFTER_SALES) {
                                orderRepository.lockByOrderNoAndCustomerId(it, customerId)
                            } else {
                                existing
                            }
                        } ?: throw OrderNotFoundException("订单不存在")
                    }
                    val ticket = supportTicketRepository.saveAndFlush(
                        SupportTicket(
                            customerId = customerId,
                            serviceType = command.serviceType,
                            priority = command.priority,
                            order = order,
                            subject = subject,
                            content = content,
                        ),
                    )
                    val ticketId = requireNotNull(ticket.id)
                    requestProtection.completeAfterCommit(acquisition.token, ticketId)
                    ticket.toView()
                } catch (ex: Exception) {
                    releaseAfterFailure(acquisition.token, ex)
                    throw ex
                }
            }
        }
    }

    override fun listCustomer(customerId: Long, query: SupportTicketPageQuery): Page<SupportTicketView> {
        requireAuthenticatedAccountId(customerId)
        val pageable = pageRequest(query.page, query.size)
        return supportTicketRepository.findAllForCustomer(
            customerId = customerId,
            status = query.status,
            serviceType = query.serviceType,
            priority = query.priority,
            pageable = pageable,
        ).map { it.toView() }
    }

    override fun getCustomer(
        customerId: Long,
        ticketId: Long,
        messagePage: Int,
        messageSize: Int,
        beforeMessageId: Long?,
    ): SupportTicketView? {
        requireAuthenticatedAccountId(customerId)
        val ticket = customerTicket(ticketId, customerId) ?: return null
        return ticket.toView(messagesFor(ticketId, messagePage, messageSize, beforeMessageId))
    }

    override fun downloadCustomerAttachment(customerId: Long, ticketId: Long, attachmentId: Long): DownloadableFile? {
        requireAuthenticatedAccountId(customerId)
        adminAccessService.requireCustomer(customerId)
        customerTicket(ticketId, customerId) ?: return null
        return openAttachment(ticketId, attachmentId)
    }

    @Transactional
    override fun sendCustomerMessage(
        customerId: Long,
        ticketId: Long,
        command: SendSupportTicketMessageCommand,
    ): SupportTicketMessageView? {
        requireAuthenticatedAccountId(customerId)
        adminAccessService.requireCustomerForWrite(customerId)
        val ticket = customerTicket(ticketId, customerId) ?: return null
        return sendMessage(ticket, customerId, SupportTicketMessageSender.CUSTOMER, command)
    }

    @Transactional
    override fun closeByCustomer(customerId: Long, ticketId: Long): SupportTicketView? {
        requireAuthenticatedAccountId(customerId)
        adminAccessService.requireCustomerForWrite(customerId)
        val ticket = customerTicket(ticketId, customerId) ?: return null
        if (ticket.status != SupportTicketStatus.CLOSED) {
            val previous = ticket.state()
            ticket.status = SupportTicketStatus.CLOSED
            ticket.closedAt = Instant.now(clock)
            supportTicketRepository.saveAndFlush(ticket)
            ticket.auditChange(customerId, previous)
        }
        return ticket.toView()
    }

    override fun listAdmin(adminId: Long, query: AdminSupportTicketQuery): Page<SupportTicketView> {
        val support = adminAccessService.isSupportStaff(adminAccessService.requireTicketStaff(adminId))
        val pageable = pageRequest(query.page, query.size)
        val orderNo = normalizeOrderNo(query.orderNo)
        return supportTicketRepository.findAllForAdmin(
            status = query.status,
            serviceType = query.serviceType,
            priority = query.priority,
            customerId = query.customerId,
            orderNo = orderNo,
            pageable = pageable,
            activeOnly = query.activeOnly,
            includeAll = !support && query.assignment == null,
            includeUnassigned = query.assignment == SupportTicketAssignmentFilter.UNASSIGNED ||
                query.assignment == SupportTicketAssignmentFilter.CLAIMABLE ||
                (support && query.assignment == null),
            assigneeId = adminId.takeIf {
                query.assignment == SupportTicketAssignmentFilter.MINE || (support && query.assignment == null)
            },
            claimableOnly = support || query.assignment == SupportTicketAssignmentFilter.CLAIMABLE,
            excludedCustomerId = adminId.takeIf { support },
        ).map { it.toView() }
    }

    override fun getAdmin(
        adminId: Long,
        ticketId: Long,
        messagePage: Int,
        messageSize: Int,
        beforeMessageId: Long?,
    ): SupportTicketView? {
        val ticket = staffTicket(ticketId, adminId) ?: return null
        return ticket.toView(messagesFor(ticketId, messagePage, messageSize, beforeMessageId))
    }

    override fun downloadAdminAttachment(adminId: Long, ticketId: Long, attachmentId: Long): DownloadableFile? {
        staffTicket(ticketId, adminId) ?: return null
        return openAttachment(ticketId, attachmentId)
    }

    private fun staffTicket(ticketId: Long, staffId: Long): SupportTicket? {
        val support = adminAccessService.isSupportStaff(adminAccessService.requireTicketStaff(staffId))
        val ticket = supportTicketRepository.findById(ticketId).orElse(null) ?: return null
        if (support && (ticket.customerId == staffId || (ticket.handledBy != staffId && !ticket.isClaimable()))) {
            throw ForbiddenException("只能查看可领取或自己负责的其他顾客的工单")
        }
        return ticket
    }

    private fun openAttachment(ticketId: Long, attachmentId: Long): DownloadableFile? {
        // Both existing message types are public to readers of their ticket.
        val attachment = supportTicketMessageAttachmentRepository.findWithFileByIdAndTicketId(attachmentId, ticketId)
            ?: return null
        return fileService.openAuthorizedFile(requireNotNull(attachment.file))
    }

    @Transactional
    override fun sendAdminMessage(
        adminId: Long,
        ticketId: Long,
        command: SendSupportTicketMessageCommand,
    ): SupportTicketMessageView? {
        val support = adminAccessService.isSupportStaff(adminAccessService.requireTicketStaff(adminId, forUpdate = true))
        val ticket = supportTicketRepository.findById(ticketId).orElse(null) ?: return null
        if (support) requireAssignedTo(ticket, adminId)
        return sendMessage(ticket, adminId, SupportTicketMessageSender.ADMIN, command)
    }

    @Transactional
    override fun updateByAdmin(
        adminId: Long,
        ticketId: Long,
        command: UpdateSupportTicketCommand,
    ): SupportTicketView? {
        val support = adminAccessService.isSupportStaff(adminAccessService.requireTicketStaff(adminId, forUpdate = true))
        val reply = normalizeOptionalMessageContent(command.reply)
        if (command.status == null && command.priority == null && reply == null) {
            throw ParamErrorException("至少提供一个要更新的字段")
        }
        val ticket = supportTicketRepository.findById(ticketId).orElse(null) ?: return null
        if (support) requireAssignedTo(ticket, adminId)
        val idempotencyKey = requestProtection.normalizeIdempotencyKey(command.idempotencyKey)
        val fingerprint = requestProtection.fingerprint(
            listOf(ticketId.toString(), command.status?.name, command.priority?.name, reply, command.version.toString()),
        )

        return when (
            val acquisition = requestProtection.acquire(
                operation = "admin-update:$ticketId",
                actorId = adminId,
                clientKey = idempotencyKey,
                fingerprint = fingerprint,
            )
        ) {
            is SupportTicketRequestProtection.Acquisition.Completed -> {
                if (acquisition.resultId != ticketId) {
                    throw IdempotencyConflictException("工单幂等结果无效，请更换 Idempotency-Key")
                }
                ticket.toView()
            }

            SupportTicketRequestProtection.Acquisition.Pending -> throw SupportTicketRequestInProgressException()
            is SupportTicketRequestProtection.Acquisition.Acquired -> {
                try {
                    requireVersion(ticket, command.version)
                    val previous = ticket.state()
                    if (ticket.status == SupportTicketStatus.CLOSED &&
                        command.status != null && command.status != SupportTicketStatus.CLOSED
                    ) {
                        throw SupportTicketStatusException("已关闭的工单不能重新打开")
                    }
                    if (ticket.status == SupportTicketStatus.RESOLVED &&
                        command.status in setOf(SupportTicketStatus.OPEN, SupportTicketStatus.IN_PROGRESS)
                    ) {
                        lockAfterSalesOrder(ticket)
                    }
                    if (reply != null) {
                        requireOpenForMessage(ticket)
                        requestProtection.requireMessageRateAllowed(
                            adminId,
                            SupportTicketMessageSender.ADMIN,
                            ticketId,
                        )
                        persistMessage(
                            ticket = ticket,
                            senderId = adminId,
                            senderType = SupportTicketMessageSender.ADMIN,
                            content = reply,
                            files = emptyList(),
                        )
                    }

                    val now = Instant.now(clock)
                    command.priority?.let { ticket.priority = it }
                    command.status?.let { nextStatus ->
                        ticket.status = nextStatus
                        when (nextStatus) {
                            SupportTicketStatus.OPEN,
                            SupportTicketStatus.IN_PROGRESS,
                            -> {
                                ticket.resolvedAt = null
                                ticket.closedAt = null
                            }

                            SupportTicketStatus.RESOLVED -> {
                                if (ticket.resolvedAt == null) ticket.resolvedAt = now
                                ticket.closedAt = null
                            }

                            SupportTicketStatus.CLOSED -> {
                                if (ticket.closedAt == null) ticket.closedAt = now
                            }
                        }
                    }
                    val saved = supportTicketRepository.saveAndFlush(ticket)
                    requestProtection.completeAfterCommit(acquisition.token, ticketId)
                    saved.auditChange(adminId, previous)
                    saved.toView()
                } catch (ex: Exception) {
                    releaseAfterFailure(acquisition.token, ex)
                    throw ex
                }
            }
        }
    }

    override fun listAssignees(adminId: Long): List<SupportTicketAssignee> {
        adminAccessService.requireAdmin(adminId)
        return adminAccessService.listAssignableTicketStaff().map {
            SupportTicketAssignee(requireNotNull(it.id), it.username)
        }
    }

    @Transactional
    override fun updateAssignment(
        actorId: Long,
        ticketId: Long,
        version: Long,
        assigneeId: Long,
    ): SupportTicketView? {
        if (assigneeId < 0) throw ParamErrorException("负责人 ID 必须为 0 或有效的后台人员 ID")
        val assignedTo = assigneeId.takeIf { it > 0L }
        val staffById = listOfNotNull(actorId, assignedTo).distinct().sorted().associateWith { userId ->
            try {
                adminAccessService.requireTicketStaff(userId, forUpdate = true)
            } catch (ex: ForbiddenException) {
                if (userId == actorId) throw ex
                null
            }
        }
        val actor = requireNotNull(staffById[actorId])
        val support = adminAccessService.isSupportStaff(actor)
        if (support && assigneeId != actorId) throw ForbiddenException("客服只能认领给自己")
        val ticket = supportTicketRepository.findById(ticketId).orElse(null) ?: return null
        if (support && ticket.customerId == actorId) throw ForbiddenException("客服不能认领自己创建的工单")
        requireVersion(ticket, version)
        if (support && !ticket.isClaimable()) throw ForbiddenException("客服只能认领未分配且未关闭的工单")
        if (assignedTo != null) {
            val assignee = staffById[assignedTo]
                ?: throw SupportTicketAssigneeException("负责人必须是启用且状态正常的管理员或客服")
            if (assignedTo == ticket.customerId && adminAccessService.isSupportStaff(assignee)) {
                throw SupportTicketAssigneeException("客服不能负责自己创建的工单")
            }
        }
        if (ticket.handledBy == assignedTo) return ticket.toView()

        val previous = ticket.state()
        ticket.handledBy = assignedTo
        val saved = supportTicketRepository.saveAndFlush(ticket)
        saved.auditChange(actorId, previous)
        return saved.toView()
    }

    private fun requireAssignedTo(ticket: SupportTicket, actorId: Long) {
        if (ticket.customerId == actorId || ticket.handledBy != actorId) {
            throw ForbiddenException("客服只能处理自己负责的其他顾客的工单")
        }
    }

    private fun SupportTicket.isClaimable(): Boolean = handledBy == null && status != SupportTicketStatus.CLOSED

    private fun lockAfterSalesOrder(ticket: SupportTicket) {
        if (ticket.serviceType != SupportServiceType.AFTER_SALES) return
        val orderId = ticket.order?.id ?: return
        orderRepository.lockById(orderId) ?: throw OrderNotFoundException("订单不存在")
    }

    private fun requireVersion(ticket: SupportTicket, version: Long) {
        if (ticket.version != version) {
            throw ObjectOptimisticLockingFailureException(SupportTicket::class.java, requireNotNull(ticket.id))
        }
    }

    private data class TicketState(
        val status: SupportTicketStatus,
        val priority: SupportTicketPriority,
        val handledBy: Long?,
    )

    private fun SupportTicket.state() = TicketState(status, priority, handledBy)

    private fun SupportTicket.auditChange(actorId: Long, before: TicketState) {
        val after = state()
        if (before == after) return
        val ticketId = requireNotNull(id)
        val savedVersion = version
        val logChange = {
            logger.info(
                "event=support_ticket_changed ticket_id={} actor_id={} version={} previous_assignee_id={} " +
                    "assignee_id={} previous_status={} status={} previous_priority={} priority={}",
                ticketId, actorId, savedVersion, before.handledBy, after.handledBy,
                before.status, after.status, before.priority, after.priority,
            )
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                override fun afterCommit() = logChange()
            })
        } else {
            logChange()
        }
    }

    private data class MessageHistory(
        val messages: List<SupportTicketMessageView>,
        val totalPages: Int,
        val totalElements: Long,
        val hasMore: Boolean,
    )

    private fun SupportTicket.toView(
        history: MessageHistory? = null,
    ): SupportTicketView = SupportTicketView(
        id = requireNotNull(id),
        customerId = customerId,
        serviceType = serviceType,
        priority = priority,
        orderNo = order?.orderNo,
        subject = subject,
        content = content,
        status = status,
        adminReply = adminReply,
        handledBy = handledBy,
        repliedAt = repliedAt,
        resolvedAt = resolvedAt,
        closedAt = closedAt,
        createdAt = createdAt,
        updatedAt = updatedAt,
        version = requireNotNull(version),
        messages = history?.messages.orEmpty(),
        messageTotalPages = history?.totalPages ?: 0,
        messageTotalElements = history?.totalElements ?: 0,
        messageHasMore = history?.hasMore ?: false,
    )

    private fun messagesFor(ticketId: Long, page: Int, size: Int, beforeMessageId: Long?): MessageHistory {
        val pageable = pageRequest(page, size)
        val (messages, total) = if (beforeMessageId == null) {
            val results = supportTicketMessageRepository.findAllByTicket_IdOrderByCreatedAtDescIdDesc(ticketId, pageable)
            results to results.totalElements
        } else {
            val anchor = supportTicketMessageRepository.findByIdAndTicket_Id(beforeMessageId, ticketId)
                ?: throw ParamErrorException("before_message_id 必须是当前工单的消息 ID")
            val results = supportTicketMessageRepository.findOlderMessages(
                ticketId,
                requireNotNull(anchor.createdAt),
                beforeMessageId,
                PageRequest.of(0, size),
            )
            results to supportTicketMessageRepository.countByTicket_Id(ticketId)
        }
        val messageIds = messages.content.map { requireNotNull(it.id) }
        val attachments = if (messageIds.isEmpty()) {
            emptyList()
        } else {
            supportTicketMessageAttachmentRepository.findAllWithFileByMessageIds(messageIds)
        }
        val attachmentsByMessageId = attachments.groupBy { requireNotNull(it.message?.id) }
        val content = messages.content.asReversed().map { message ->
            message.toView(attachmentsByMessageId[message.id].orEmpty())
        }
        val totalPages = Math.ceilDiv(total, size.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return MessageHistory(content, totalPages, total, messages.hasNext())
    }

    private fun sendMessage(
        ticket: SupportTicket,
        senderId: Long,
        senderType: SupportTicketMessageSender,
        command: SendSupportTicketMessageCommand,
    ): SupportTicketMessageView {
        val ticketId = requireNotNull(ticket.id)
        val content = normalizeOptionalMessageContent(command.content)
        if (content == null && command.files.isEmpty()) {
            throw ParamErrorException("消息正文和附件不能同时为空")
        }
        val idempotencyKey = requestProtection.normalizeIdempotencyKey(command.idempotencyKey)
        val fingerprint = requestProtection.fingerprint(
            fields = listOf(ticketId.toString(), senderType.name, content),
            files = command.files,
        )

        return when (
            val acquisition = requestProtection.acquire(
                operation = "${senderType.name.lowercase()}-message:$ticketId",
                actorId = senderId,
                clientKey = idempotencyKey,
                fingerprint = fingerprint,
                replayOnly = command.replayOnly,
            )
        ) {
            is SupportTicketRequestProtection.Acquisition.Completed -> {
                val message = supportTicketMessageRepository.findByIdAndTicket_Id(acquisition.resultId, ticketId)
                if (message == null || message.senderId != senderId || message.senderType != senderType) {
                    throw SupportTicketResultUnknownException()
                }
                val attachments = supportTicketMessageAttachmentRepository.findAllWithFileByMessageIds(
                    listOf(requireNotNull(message.id)),
                )
                message.toView(attachments)
            }

            SupportTicketRequestProtection.Acquisition.Pending -> throw SupportTicketRequestInProgressException()
            is SupportTicketRequestProtection.Acquisition.Acquired -> {
                try {
                    requireOpenForMessage(ticket)
                    requestProtection.requireMessageRateAllowed(senderId, senderType, ticketId)
                    requestProtection.requireAttachmentQuota(senderId, senderType, ticketId, command.files)
                    if (senderType == SupportTicketMessageSender.CUSTOMER && ticket.status == SupportTicketStatus.RESOLVED) {
                        lockAfterSalesOrder(ticket)
                    }
                    val previous = ticket.state()
                    val saved = persistMessage(ticket, senderId, senderType, content, command.files)
                    supportTicketRepository.saveAndFlush(ticket)
                    requestProtection.completeAfterCommit(acquisition.token, saved.id)
                    ticket.auditChange(senderId, previous)
                    saved
                } catch (ex: Exception) {
                    releaseAfterFailure(acquisition.token, ex)
                    throw ex
                }
            }
        }
    }

    private fun persistMessage(
        ticket: SupportTicket,
        senderId: Long,
        senderType: SupportTicketMessageSender,
        content: String?,
        files: List<MultipartFile>,
    ): SupportTicketMessageView {
        requireOpenForMessage(ticket)
        val uploaded = if (files.isEmpty()) emptyList() else fileService.uploadTicketAttachments(senderId, files)
        val message = SupportTicketMessage(
            ticket = ticket,
            senderId = senderId,
            senderType = senderType,
            content = content,
        )
        uploaded.forEach { file ->
            message.attachments += SupportTicketMessageAttachment(
                message = message,
                file = file,
            )
        }
        val saved = supportTicketMessageRepository.saveAndFlush(message)
        val now = Instant.now(clock)
        // Even a follow-up with the same timestamp must invalidate an open detail's version.
        ticket.updatedAt = if (ticket.updatedAt == now) now.plusNanos(1) else now
        when (senderType) {
            SupportTicketMessageSender.CUSTOMER -> {
                if (ticket.status == SupportTicketStatus.RESOLVED) {
                    ticket.status = SupportTicketStatus.OPEN
                    ticket.resolvedAt = null
                }
            }

            SupportTicketMessageSender.ADMIN -> {
                content?.let { ticket.adminReply = it }
                ticket.repliedAt = now
                if (ticket.handledBy == null) ticket.handledBy = senderId
                if (ticket.status == SupportTicketStatus.OPEN) ticket.status = SupportTicketStatus.IN_PROGRESS
            }
        }
        return saved.toView(saved.attachments)
    }

    private fun SupportTicketMessage.toView(
        attachments: List<SupportTicketMessageAttachment>,
    ): SupportTicketMessageView = SupportTicketMessageView(
        id = requireNotNull(id),
        senderId = senderId,
        senderType = senderType,
        content = content,
        attachments = attachments.map { attachment ->
            val file = requireNotNull(attachment.file)
            SupportTicketAttachmentView(
                id = requireNotNull(attachment.id),
                fileId = file.id,
                fileName = file.originalFilename,
                contentType = file.contentType,
                sizeBytes = file.sizeBytes,
            )
        },
        createdAt = createdAt,
    )

    private fun requireOpenForMessage(ticket: SupportTicket) {
        if (ticket.status == SupportTicketStatus.CLOSED) {
            throw SupportTicketStatusException("已关闭的工单不能继续发送消息")
        }
    }
    private fun requireAuthenticatedAccountId(accountId: Long) {
        if (accountId <= 0) throw ParamErrorException("用户 ID 无效")
    }

    /** 工单按客户 ID 隔离；已存在但归属其他客户时必须返回 403。 */
    private fun customerTicket(ticketId: Long, customerId: Long): SupportTicket? {
        supportTicketRepository.findByIdAndCustomerId(ticketId, customerId)?.let { return it }
        val ticket = supportTicketRepository.findWithOrderById(ticketId) ?: return null
        if (ticket.customerId != customerId) {
            throw ForbiddenException("只能访问自己的工单")
        }
        return ticket
    }

    private fun normalizeRequiredText(value: String, maxLength: Int, fieldName: String): String {
        val normalized = value.trim()
        if (normalized.isEmpty()) throw ParamErrorException("$fieldName 不能为空")
        if (normalized.length > maxLength) {
            throw ParamErrorException("$fieldName 不能超过 $maxLength 个字符")
        }
        return normalized
    }

    private fun normalizeOptionalMessageContent(value: String?): String? {
        val normalized = value?.trim()?.takeIf(String::isNotEmpty) ?: return null
        if (normalized.length > CONTENT_MAX_LENGTH) {
            throw ParamErrorException("消息正文不能超过 $CONTENT_MAX_LENGTH 个字符")
        }
        return normalized
    }

    private fun normalizeOrderNo(value: String?): String? {
        val normalized = value?.trim()?.takeIf(String::isNotEmpty) ?: return null
        if (normalized.length > ORDER_NO_MAX_LENGTH) {
            throw ParamErrorException("订单编号不能超过 $ORDER_NO_MAX_LENGTH 个字符")
        }
        return normalized
    }

    private fun releaseAfterFailure(token: SupportTicketRequestProtection.Token, original: Exception) {
        try {
            requestProtection.release(token)
        } catch (releaseFailure: Exception) {
            original.addSuppressed(releaseFailure)
        }
    }

    private fun pageRequest(page: Int, size: Int): PageRequest {
        if (page < 0 || size !in 1..MAX_PAGE_SIZE) {
            throw ParamErrorException("分页参数无效")
        }
        return PageRequest.of(page, size)
    }

    private companion object {
        val logger = LoggerFactory.getLogger(SupportTicketServiceImpl::class.java)
        const val SUBJECT_MAX_LENGTH = 120
        const val CONTENT_MAX_LENGTH = 5_000
        const val ORDER_NO_MAX_LENGTH = 32
        const val MAX_PAGE_SIZE = 100
    }
}
