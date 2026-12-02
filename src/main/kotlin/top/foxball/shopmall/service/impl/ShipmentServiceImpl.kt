package top.foxball.shopmall.service.impl

import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType
import org.slf4j.LoggerFactory
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.entity.jdbc.CarrierCode
import top.foxball.shopmall.entity.jdbc.NormalizedTrackingStatus
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.Shipment
import top.foxball.shopmall.entity.jdbc.ShipmentItem
import top.foxball.shopmall.entity.jdbc.ShipmentStatus
import top.foxball.shopmall.entity.jdbc.TrackSource
import top.foxball.shopmall.entity.jdbc.hasRemoteLabelEvidence
import top.foxball.shopmall.config.LogisticsProperties
import top.foxball.shopmall.handler.ForbiddenException
import top.foxball.shopmall.handler.OrderNotFoundException
import top.foxball.shopmall.handler.OrderStatusException
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.handler.ShipmentAllocationConflictException
import top.foxball.shopmall.handler.ShipmentNotFoundException
import top.foxball.shopmall.handler.ShipmentStatusException
import top.foxball.shopmall.handler.TrackingNumberConflictException
import top.foxball.shopmall.logistics.Carrier
import top.foxball.shopmall.logistics.CarrierRegistry
import top.foxball.shopmall.logistics.TrackingEvent
import top.foxball.shopmall.repository.FulfillmentQueryRepository
import top.foxball.shopmall.repository.LogisticsIdempotencyRepository
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.ShipmentItemRepository
import top.foxball.shopmall.repository.ShipmentRepository
import top.foxball.shopmall.repository.ShipmentTrackRepository
import top.foxball.shopmall.repository.StripeWebhookEventRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.AdminShipmentQuery
import top.foxball.shopmall.service.DomainEventPublisher
import top.foxball.shopmall.service.PaymentDisputeCase
import top.foxball.shopmall.service.ShipmentDetails
import top.foxball.shopmall.service.ShipmentCarrierOption
import top.foxball.shopmall.service.ShipmentOptions
import top.foxball.shopmall.service.ShipmentService
import top.foxball.shopmall.service.TrackingAssociationPendingException
import top.foxball.shopmall.service.payMent.stripe.STRIPE_CHARGEBACK_LOST
import top.foxball.shopmall.shared.LogisticsIdempotencyService
import top.foxball.shopmall.shared.ShipmentNoGenerator
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant

@Service
@Transactional(readOnly = true)
class ShipmentServiceImpl(
    private val orderRepository: OrderRepository,
    private val orderItemRepository: OrderItemRepository,
    private val shipmentRepository: ShipmentRepository,
    private val shipmentItemRepository: ShipmentItemRepository,
    private val shipmentTrackRepository: ShipmentTrackRepository,
    private val logisticsIdempotencyRepository: LogisticsIdempotencyRepository,
    private val fulfillmentQueryRepository: FulfillmentQueryRepository,
    private val carrierRegistry: CarrierRegistry,
    private val adminAccessService: AdminAccessService,
    private val eventPublisher: DomainEventPublisher,
    private val idempotencyService: LogisticsIdempotencyService,
    private val shipmentNoGenerator: ShipmentNoGenerator,
    private val entityManager: EntityManager,
    private val clock: Clock,
    private val outboxEventRepository: OutboxEventRepository,
    private val stripeWebhookEventRepository: StripeWebhookEventRepository,
    private val logisticsProperties: LogisticsProperties,
) : ShipmentService {

    override fun shipmentOptions(orderNo: String, adminId: Long): ShipmentOptions {
        adminAccessService.requireAdmin(adminId)
        val order = orderRepository.findByOrderNo(orderNo) ?: throw OrderNotFoundException()
        val carriers = CarrierCode.entries.mapNotNull { code ->
            carrierRegistry.find(code)?.let { carrier ->
                ShipmentCarrierOption(code, !carrier.capabilities.remoteLabel)
            }
        }
        val dispatchBlockReason = dispatchBlockReason(order)
        val createBlockReason = dispatchBlockReason ?: shipmentCreationBlockReason(order)
            ?: "没有可分配的订单商品行".takeIf {
                val itemIds = orderItemRepository.findAllByOrder_IdOrderByVariantIdAsc(requireNotNull(order.id))
                    .map { requireNotNull(it.id) }
                itemIds.isEmpty() || shipmentItemRepository.findActiveAllocations(itemIds).size == itemIds.size
            }
        return ShipmentOptions(
            canCreate = createBlockReason == null,
            canDispatch = dispatchBlockReason == null,
            blockReason = createBlockReason ?: dispatchBlockReason,
            carriers = carriers,
        )
    }

    @Transactional
    override fun createShipment(
        orderNo: String,
        carrierCode: CarrierCode,
        trackingNo: String?,
        orderItemIds: List<Long>,
        quantities: List<Int>,
        note: String?,
        adminId: Long,
        idempotencyKey: String,
    ): ShipmentDetails {
        adminAccessService.requireAdmin(adminId)
        // 幂等哈希必须对 items 顺序不敏感：客户端重试时若调换行项顺序（语义等价），
        // 原始 toString 会让 hash 变化 → 误判为「同 key+不同请求」返回 409。
        // 故按 orderItemId 稳定排序后再拼接。
        if (orderItemIds.isEmpty() || orderItemIds.size > 50) {
            throw ParamErrorException("运单商品行数量必须在 1 到 50 之间")
        }
        if (orderItemIds.size != quantities.size) {
            throw ParamErrorException("订单商品行与数量必须一一对应")
        }
        if (orderItemIds.any { it < 1 } || quantities.any { it < 1 }) {
            throw ParamErrorException("订单商品行 ID 和数量必须大于 0")
        }
        if (trackingNo != null && trackingNo.length > 64) {
            throw ParamErrorException("物流追踪号不能超过 64 个字符")
        }
        if (note != null && note.length > 200) {
            throw ParamErrorException("运单备注不能超过 200 个字符")
        }
        val normalizedItems = orderItemIds.zip(quantities).sortedBy { it.first }
        val requestHash = idempotencyService.requestHash(
            "$orderNo|$carrierCode|${trackingNo.orEmpty()}|$normalizedItems|${note.orEmpty()}",
        )
        val order = orderRepository.lockByOrderNo(orderNo) ?: throw OrderNotFoundException()
        replay(adminId, CREATE_SHIPMENT, idempotencyKey, requestHash)?.let {
            val shipment = shipmentRepository.findById(it).orElse(null) ?: throw ShipmentNotFoundException()
            return ShipmentDetails(
                shipment = shipment,
                orderNo = order.orderNo,
                items = shipmentItemRepository.findAllByShipment_IdOrderById(it),
                tracks = shipmentTrackRepository.findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(it),
            )
        }
        dispatchBlockReason(order)?.let { throw OrderStatusException(it) }
        shipmentCreationBlockReason(order)?.let { throw OrderStatusException(it) }
        val orderId = requireNotNull(order.id)
        val requestIds = orderItemIds
        if (requestIds.distinct().size != requestIds.size) {
            throw ParamErrorException("运单商品行不能重复")
        }
        val orderItems = orderItemRepository.findAllByIdForOrder(requestIds, orderId)
        if (orderItems.size != requestIds.size) {
            throw ParamErrorException("运单包含不属于该订单的商品行")
        }
        val requestedQuantities = orderItemIds.zip(quantities).toMap()
        if (orderItems.any { requestedQuantities[it.id] != it.quantity }) {
            throw ParamErrorException("本期仅支持完整分配订单行数量")
        }
        if (shipmentItemRepository.countActiveAllocations(requestIds) > 0) {
            throw ShipmentAllocationConflictException()
        }

        val carrier = carrierRegistry.find(carrierCode)
            ?: throw ParamErrorException("承运商未启用或尚未接入")
        val normalizedTrackingNo = trackingNo?.trim()?.takeIf { it.isNotEmpty() }
        if (!carrier.capabilities.remoteLabel && normalizedTrackingNo == null) {
            throw ParamErrorException("该承运商创建运单时必须提供 trackingNo")
        }
        // remoteLabel 运单的最终 trackingNo 必须由承运商 createLabel 返回，禁止客户端预填：
        // 否则 LABEL_PENDING 运单会带 trackingNoNormalized，使 webhook 能按单号反查到它，
        // 在 outbox 尚未创建面单时就命中 IN_TRANSIT/DELIVERED 轨迹（缺陷3 的竞态入口）。
        if (carrier.capabilities.remoteLabel && normalizedTrackingNo != null) {
            throw ParamErrorException("远程面单承运商的 trackingNo 由系统在面单生成后回填，不可预填")
        }
        val normalizedTrackingKey = normalizedTrackingNo?.let(carrier::normalizeTrackingNo)
        if (normalizedTrackingKey != null) {
            if (normalizedTrackingKey.isBlank() || normalizedTrackingKey.length > 64) {
                throw ParamErrorException("标准化物流追踪号必须为 1 到 64 个字符且不能全为空白")
            }
            shipmentRepository.lockTrackingNumber(carrierCode, normalizedTrackingKey)
            if (shipmentRepository.findTrackingIdentities(carrierCode, normalizedTrackingKey).isNotEmpty()) {
                throw TrackingNumberConflictException()
            }
        }
        val shipment = shipmentRepository.saveAndFlush(
            Shipment(
                shipmentNo = shipmentNoGenerator.next(),
                orderId = orderId,
                carrierCode = carrierCode,
                trackingNo = normalizedTrackingNo,
                trackingNoNormalized = normalizedTrackingKey,
                status = if (carrier.capabilities.remoteLabel) {
                    ShipmentStatus.LABEL_PENDING
                } else {
                    ShipmentStatus.LABEL_CREATED
                },
                shippingAddress = order.shippingAddress.copySnapshot(),
                trackingUrl = normalizedTrackingNo?.let(carrier::trackingUrl),
                createdBy = adminId,
                note = note,
            ),
        )
        shipmentItemRepository.saveAllAndFlush(
            orderItems.map { item ->
                ShipmentItem(
                    shipment = shipment,
                    orderItemId = requireNotNull(item.id),
                    orderItemSnapshot = item.productSnapshot,
                    quantity = item.quantity,
                )
            },
        )
        val shipmentId = requireNotNull(shipment.id)
        if (shipment.status == ShipmentStatus.LABEL_PENDING) {
            eventPublisher.publishInTx(
                "SHIPMENT",
                shipmentId,
                "SHIPMENT_LABEL_REQUESTED",
                "{\"shipmentId\":$shipmentId}",
            )
        }
        idempotencyService.record(adminId, CREATE_SHIPMENT, idempotencyKey, requestHash, shipmentId)
        entityManager.flush()
        val created = shipmentRepository.findById(shipmentId).orElse(null) ?: throw ShipmentNotFoundException()
        return ShipmentDetails(
            shipment = created,
            orderNo = order.orderNo,
            items = shipmentItemRepository.findAllByShipment_IdOrderById(shipmentId),
            tracks = shipmentTrackRepository.findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(shipmentId),
        )
    }

    override fun listAdmin(orderNo: String, adminId: Long): List<ShipmentDetails> {
        adminAccessService.requireAdmin(adminId)
        val order = orderRepository.findByOrderNo(orderNo) ?: throw OrderNotFoundException()
        return shipmentRepository.findAllByOrderIdOrderByCreatedAtAsc(requireNotNull(order.id))
            .map { shipment ->
                val shipmentId = requireNotNull(shipment.id)
                ShipmentDetails(
                    shipment = shipment,
                    orderNo = order.orderNo,
                    items = shipmentItemRepository.findAllByShipment_IdOrderById(shipmentId),
                    tracks = shipmentTrackRepository
                        .findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(shipmentId),
                )
            }
    }

    override fun listAdmin(adminId: Long, query: AdminShipmentQuery): Page<ShipmentDetails> {
        adminAccessService.requireAdmin(adminId)
        if (query.page < 0 || query.size !in 1..100) {
            throw ParamErrorException("分页参数无效")
        }
        val orderNo = query.orderNo?.trim()?.takeIf(String::isNotEmpty)
        val trackingNo = query.trackingNo?.trim()?.takeIf(String::isNotEmpty).orEmpty()
        val shipments = shipmentRepository.findAllForAdmin(
            status = query.status,
            deleted = ShipmentStatus.DELETED,
            carrier = query.carrier,
            orderNo = orderNo,
            trackingNo = trackingNo,
            hasError = query.hasError,
            pageable = PageRequest.of(query.page, query.size),
        )
        if (shipments.isEmpty) {
            return PageImpl(emptyList(), shipments.pageable, shipments.totalElements)
        }

        val shipmentIds = shipments.content.map { requireNotNull(it.id) }
        val orderNosById = orderRepository.findAllById(shipments.content.map(Shipment::orderId).distinct())
            .associate { requireNotNull(it.id) to it.orderNo }
        val itemsByShipmentId = shipmentItemRepository
            .findAllByShipment_IdInOrderByShipment_IdAscIdAsc(shipmentIds)
            .groupBy { requireNotNull(it.shipment?.id) }
        val tracksByShipmentId = shipmentTrackRepository
            .findAllByShipment_IdInOrderByShipment_IdAscOccurredAtAscCarrierEventIdAsc(shipmentIds)
            .groupBy { requireNotNull(it.shipment?.id) }
        val details = shipments.content.map { shipment ->
            val shipmentId = requireNotNull(shipment.id)
            ShipmentDetails(
                shipment = shipment,
                orderNo = orderNosById[shipment.orderId] ?: throw OrderNotFoundException(),
                items = itemsByShipmentId[shipmentId].orEmpty(),
                tracks = tracksByShipmentId[shipmentId].orEmpty(),
            )
        }
        return PageImpl(details, shipments.pageable, shipments.totalElements)
    }

    override fun getAdmin(shipmentNo: String, adminId: Long): ShipmentDetails {
        adminAccessService.requireAdmin(adminId)
        val shipment = shipmentRepository.findByShipmentNo(shipmentNo) ?: throw ShipmentNotFoundException()
        val order = orderRepository.findById(shipment.orderId).orElse(null) ?: throw OrderNotFoundException()
        val shipmentId = requireNotNull(shipment.id)
        return ShipmentDetails(
            shipment = shipment,
            orderNo = order.orderNo,
            items = shipmentItemRepository.findAllByShipment_IdOrderById(shipmentId),
            tracks = shipmentTrackRepository.findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(shipmentId),
        )
    }

    @Transactional
    override fun deleteShipment(shipmentNo: String, adminId: Long): Shipment {
        adminAccessService.requireAdmin(adminId)
        val identity = shipmentRepository.findIdentityByShipmentNo(shipmentNo) ?: throw ShipmentNotFoundException()
        orderRepository.lockById(identity.orderId) ?: throw OrderNotFoundException()
        val shipment = lockShipment(identity.shipmentId) ?: throw ShipmentNotFoundException()
        if (shipment.shippedAt != null || shipment.deliveredAt != null) {
            throw ShipmentStatusException("已发货或签收的运单必须保留履约记录")
        }
        if (shipment.status == ShipmentStatus.DELETED) {
            return shipment
        }
        if (shipment.status != ShipmentStatus.CANCELLED) {
            throw ShipmentStatusException("只有未发货且已取消的运单才能删除")
        }

        val shipmentId = requireNotNull(shipment.id)
        shipment.status = ShipmentStatus.DELETED
        shipment.nextTrackPollAt = null
        shipment.pollLeaseOwner = null
        shipment.pollLeaseUntil = null
        shipmentRepository.saveAndFlush(shipment)
        shipmentItemRepository.releaseAllocatedByShipmentId(
            shipmentId = shipmentId,
            at = clock.instant(),
            reason = "SHIPMENT_DELETED",
        )
        entityManager.clear()
        return shipmentRepository.findById(shipmentId).orElse(null) ?: throw ShipmentNotFoundException()
    }

    @Transactional
    override fun permanentlyDeleteShipment(shipmentNo: String, adminId: Long) {
        adminAccessService.requireAdmin(adminId)
        val identity = shipmentRepository.findIdentityByShipmentNo(shipmentNo) ?: throw ShipmentNotFoundException()
        orderRepository.lockById(identity.orderId) ?: throw OrderNotFoundException()
        val shipment = lockShipment(identity.shipmentId) ?: throw ShipmentNotFoundException()
        if (shipment.status != ShipmentStatus.DELETED) {
            throw ShipmentStatusException("只有已逻辑删除的运单才能永久删除")
        }
        if (shipment.shippedAt != null || shipment.deliveredAt != null) {
            throw ShipmentStatusException("已发货或签收的运单必须保留履约记录")
        }
        if (shipment.hasRemoteLabelEvidence()) {
            throw ShipmentStatusException("已生成远程面单的运单必须保留承运商货权核查记录")
        }

        val shipmentId = requireNotNull(shipment.id)
        shipmentTrackRepository.deleteAllByShipmentId(shipmentId)
        shipmentItemRepository.deleteAllByShipmentId(shipmentId)
        logisticsIdempotencyRepository.deleteAllByShipmentId(shipmentId)
        entityManager.clear()
        if (shipmentRepository.deleteByIdAndStatus(shipmentId, ShipmentStatus.DELETED) != 1) {
            throw ShipmentStatusException("只有已逻辑删除的运单才能永久删除")
        }
    }

    override fun listCustomer(orderNo: String, userId: Long): List<ShipmentDetails> {
        val order = findCustomerOrder(orderNo, userId)
        return shipmentRepository.findAllByOrderIdAndStatusNotOrderByCreatedAtAsc(
            requireNotNull(order.id),
            ShipmentStatus.DELETED,
        )
            .map { shipment ->
                val shipmentId = requireNotNull(shipment.id)
                ShipmentDetails(
                    shipment = shipment,
                    orderNo = order.orderNo,
                    items = shipmentItemRepository.findAllByShipment_IdOrderById(shipmentId),
                    tracks = shipmentTrackRepository
                        .findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(shipmentId),
                )
            }
    }

    override fun getCustomer(orderNo: String, shipmentNo: String, userId: Long): ShipmentDetails {
        val order = findCustomerOrder(orderNo, userId)
        val shipment = shipmentRepository.findByShipmentNoAndStatusNot(shipmentNo, ShipmentStatus.DELETED)
            ?: throw ShipmentNotFoundException()
        if (shipment.orderId != order.id) throw ForbiddenException("只能访问自己的运单")
        val shipmentId = requireNotNull(shipment.id)
        return ShipmentDetails(
            shipment = shipment,
            orderNo = order.orderNo,
            items = shipmentItemRepository.findAllByShipment_IdOrderById(shipmentId),
            tracks = shipmentTrackRepository.findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(shipmentId),
        )
    }

    override fun trackByTrackingNumber(
        carrierCode: CarrierCode,
        trackingNo: String,
        userId: Long,
    ): ShipmentDetails {
        val carrier = carrierRegistry.find(carrierCode) ?: throw ShipmentNotFoundException()
        val matches = shipmentRepository.findTrackingIdentities(
            carrierCode,
            carrier.normalizeTrackingNo(trackingNo),
        )
        val shipment = matches.singleOrNull()
            ?.let { shipmentRepository.findById(it.shipmentId).orElse(null) }
        if (shipment == null || shipment.status == ShipmentStatus.DELETED) {
            throw ShipmentNotFoundException()
        }
        val order = orderRepository.findById(shipment.orderId).orElse(null) ?: throw ShipmentNotFoundException()
        // 非本人（且非管理员）与"运单不存在"返回同一个 404，避免通过 403/404 差异
        // 把运单号查询端点当作存在性预言机来探测他人运单是否存在。
        if (order.customerId != userId && !adminAccessService.isAdmin(userId)) {
            throw ShipmentNotFoundException()
        }
        val shipmentId = requireNotNull(shipment.id)
        return ShipmentDetails(
            shipment = shipment,
            orderNo = order.orderNo,
            items = shipmentItemRepository.findAllByShipment_IdOrderById(shipmentId),
            tracks = shipmentTrackRepository.findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(shipmentId),
        )
    }

    @Transactional
    override fun dispatchShipment(
        shipmentNo: String,
        note: String?,
        adminId: Long,
        idempotencyKey: String,
    ): ShipmentDetails {
        adminAccessService.requireAdmin(adminId)
        if (note != null && note.length > 200) {
            throw ParamErrorException("运单备注不能超过 200 个字符")
        }
        val requestHash = idempotencyService.requestHash("$shipmentNo|${note.orEmpty()}")
        val identity = shipmentRepository.findIdentityByShipmentNo(shipmentNo) ?: throw ShipmentNotFoundException()
        val order = orderRepository.lockById(identity.orderId) ?: throw OrderNotFoundException()
        val shipment = lockShipment(identity.shipmentId) ?: throw ShipmentNotFoundException()
        requireMutableShipment(shipment)
        if (replay(adminId, DISPATCH_SHIPMENT, idempotencyKey, requestHash) != null) {
            val shipmentId = requireNotNull(shipment.id)
            return ShipmentDetails(
                shipment = shipment,
                orderNo = order.orderNo,
                items = shipmentItemRepository.findAllByShipment_IdOrderById(shipmentId),
                tracks = shipmentTrackRepository
                    .findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(shipmentId),
            )
        }
        note?.let { shipment.note = it }
        ensureDispatchedLocked(order, shipment, clock.instant())
        val shipmentId = requireNotNull(shipment.id)
        idempotencyService.record(adminId, DISPATCH_SHIPMENT, idempotencyKey, requestHash, shipmentId)
        entityManager.flush()
        val dispatched = shipmentRepository.findById(shipmentId).orElse(null) ?: throw ShipmentNotFoundException()
        return ShipmentDetails(
            shipment = dispatched,
            orderNo = order.orderNo,
            items = shipmentItemRepository.findAllByShipment_IdOrderById(shipmentId),
            tracks = shipmentTrackRepository.findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(shipmentId),
        )
    }

    @Transactional
    override fun cancelShipment(
        shipmentNo: String,
        reason: String,
        adminId: Long,
        idempotencyKey: String,
    ): ShipmentDetails {
        adminAccessService.requireAdmin(adminId)
        if (reason.isBlank() || reason.length > 200) {
            throw ParamErrorException("取消原因不能为空且不能超过 200 个字符")
        }
        val requestHash = idempotencyService.requestHash("$shipmentNo|$reason")
        val identity = shipmentRepository.findIdentityByShipmentNo(shipmentNo) ?: throw ShipmentNotFoundException()
        val order = orderRepository.lockById(identity.orderId) ?: throw OrderNotFoundException()
        val shipment = lockShipment(identity.shipmentId) ?: throw ShipmentNotFoundException()
        requireMutableShipment(shipment)
        if (replay(adminId, CANCEL_SHIPMENT, idempotencyKey, requestHash) != null) {
            val shipmentId = requireNotNull(shipment.id)
            return ShipmentDetails(
                shipment = shipment,
                orderNo = order.orderNo,
                items = shipmentItemRepository.findAllByShipment_IdOrderById(shipmentId),
                tracks = shipmentTrackRepository
                    .findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(shipmentId),
            )
        }
        if (shipment.status !in cancellableStatuses || shipment.shippedAt != null || shipment.deliveredAt != null) {
            throw ShipmentStatusException("只有未发出的运单可以取消")
        }
        val carrier = carrierRegistry.require(shipment.carrierCode)
        val shipmentId = requireNotNull(shipment.id)
        val remoteLabel = carrier.capabilities.remoteLabel
        val changed = if (remoteLabel) {
            shipmentRepository.markCancelPending(
                shipmentId,
                cancellableStatuses,
                ShipmentStatus.CANCEL_PENDING,
                reason,
            )
        } else {
            shipmentRepository.markCancelledImmediate(
                shipmentId,
                cancellableStatuses,
                ShipmentStatus.CANCELLED,
                reason,
            )
        }
        if (changed != 1) throw ShipmentStatusException("只有未发出的运单可以取消")
        if (!remoteLabel) {
            shipmentItemRepository.releaseAllocatedByShipmentId(shipmentId, clock.instant(), reason)
        }
        eventPublisher.publishInTx(
            "SHIPMENT",
            shipmentId,
            if (remoteLabel) "SHIPMENT_CANCEL_REQUESTED" else "SHIPMENT_CANCELLED",
            "{\"shipmentId\":$shipmentId}",
        )
        idempotencyService.record(adminId, CANCEL_SHIPMENT, idempotencyKey, requestHash, shipmentId)
        entityManager.flush()
        val cancelled = shipmentRepository.findById(shipmentId).orElse(null) ?: throw ShipmentNotFoundException()
        return ShipmentDetails(
            shipment = cancelled,
            orderNo = order.orderNo,
            items = shipmentItemRepository.findAllByShipment_IdOrderById(shipmentId),
            tracks = shipmentTrackRepository.findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(shipmentId),
        )
    }

    @Transactional
    override fun markManualDelivered(
        shipmentNo: String,
        occurredAt: Instant?,
        reason: String,
        adminId: Long,
        idempotencyKey: String,
    ): ShipmentDetails {
        adminAccessService.requireAdmin(adminId)
        if (reason.isBlank() || reason.length > 200) {
            throw ParamErrorException("签收原因不能为空且不能超过 200 个字符")
        }
        val requestHash = idempotencyService.requestHash("$shipmentNo|${occurredAt ?: ""}|$reason")
        val identity = shipmentRepository.findIdentityByShipmentNo(shipmentNo) ?: throw ShipmentNotFoundException()
        val order = orderRepository.lockById(identity.orderId) ?: throw OrderNotFoundException()
        val shipment = lockShipment(identity.shipmentId) ?: throw ShipmentNotFoundException()
        requireMutableShipment(shipment)
        if (replay(adminId, DELIVER_SHIPMENT, idempotencyKey, requestHash) != null) {
            val shipmentId = requireNotNull(shipment.id)
            return ShipmentDetails(
                shipment = shipment,
                orderNo = order.orderNo,
                items = shipmentItemRepository.findAllByShipment_IdOrderById(shipmentId),
                tracks = shipmentTrackRepository
                    .findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(shipmentId),
            )
        }
        if (shipment.carrierCode != CarrierCode.MANUAL) {
            throw ShipmentStatusException("该入口仅支持 MANUAL 运单签收")
        }
        if (shipment.status == ShipmentStatus.LABEL_CREATED && shipment.shippedAt == null && occurredAt != null) {
            throw ParamErrorException("尚未记录发货时间的运单只能按当前时间签收，请省略 occurred_at")
        }
        // 终态校验：MANUAL 运单已签收/取消/取消中时拒绝重入，避免不同 Idempotency-Key 再次调
        // delivered 时因 carrierEventId 不同而插入重复 MANUAL_DELIVERED 轨迹并触发整单重放。
        when (shipment.status) {
            ShipmentStatus.DELIVERED -> throw ShipmentStatusException("运单已签收，不可重复签收")
            ShipmentStatus.CANCEL_PENDING -> throw ShipmentStatusException("运单取消中，不可签收")
            ShipmentStatus.CANCELLED -> throw ShipmentStatusException("运单已取消，不可签收")
            else -> Unit
        }
        val deliveredAt = occurredAt ?: clock.instant()
        if (deliveredAt.isAfter(clock.instant().plusSeconds(300))) {
            throw ParamErrorException("签收时间不能晚于当前时间")
        }
        if (shipment.shippedAt != null && deliveredAt.isBefore(shipment.shippedAt)) {
            throw ParamErrorException("签收时间不能早于运单发出时间")
        }
        val event = TrackingEvent(
            trackingNo = requireNotNull(shipment.trackingNo),
            carrierEventId = "manual:${shipment.id}:${sha256(idempotencyKey).take(32)}",
            statusCode = "MANUAL_DELIVERED",
            normalizedStatus = NormalizedTrackingStatus.DELIVERED,
            location = null,
            description = reason,
            occurredAt = deliveredAt,
            raw = null,
        )
        applyTrackingEventLocked(order, shipment, event, TrackSource.MANUAL)
        val shipmentId = requireNotNull(shipment.id)
        idempotencyService.record(adminId, DELIVER_SHIPMENT, idempotencyKey, requestHash, shipmentId)
        entityManager.flush()
        val delivered = shipmentRepository.findById(shipmentId).orElse(null) ?: throw ShipmentNotFoundException()
        return ShipmentDetails(
            shipment = delivered,
            orderNo = order.orderNo,
            items = shipmentItemRepository.findAllByShipment_IdOrderById(shipmentId),
            tracks = shipmentTrackRepository.findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(shipmentId),
        )
    }

    @Transactional
    override fun markCustomerDelivered(
        orderNo: String,
        shipmentNo: String,
        userId: Long,
        idempotencyKey: String,
    ): ShipmentDetails {
        val order = orderRepository.lockByOrderNo(orderNo) ?: throw OrderNotFoundException()
        if (order.status == OrderStatus.DELETED) throw OrderNotFoundException()
        if (order.customerId != userId) throw ForbiddenException("只能访问自己的订单")
        val identity = shipmentRepository.findIdentityByShipmentNo(shipmentNo) ?: throw ShipmentNotFoundException()
        if (identity.orderId != order.id) throw ShipmentNotFoundException()
        val shipment = lockShipment(identity.shipmentId) ?: throw ShipmentNotFoundException()
        requireMutableShipment(shipment)
        val reason = "Customer confirmed delivery"
        val requestHash = idempotencyService.requestHash("$orderNo|$shipmentNo")
        replay(userId, CUSTOMER_DELIVER_SHIPMENT, idempotencyKey, requestHash)?.let { shipmentId ->
            val current = shipmentRepository.findById(shipmentId).orElse(null) ?: throw ShipmentNotFoundException()
            return ShipmentDetails(
                shipment = current,
                orderNo = order.orderNo,
                items = shipmentItemRepository.findAllByShipment_IdOrderById(shipmentId),
                tracks = shipmentTrackRepository.findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(shipmentId),
            )
        }
        when (shipment.status) {
            ShipmentStatus.DELIVERED -> throw ShipmentStatusException("运单已签收，不可重复签收")
            ShipmentStatus.IN_TRANSIT, ShipmentStatus.OUT_FOR_DELIVERY -> Unit
            ShipmentStatus.CANCEL_PENDING -> throw ShipmentStatusException("运单取消中，不可签收")
            ShipmentStatus.CANCELLED -> throw ShipmentStatusException("运单已取消，不可签收")
            else -> throw ShipmentStatusException("当前运单尚未进入派送阶段")
        }
        val deliveredAt = clock.instant()
        val event = TrackingEvent(
            trackingNo = shipment.trackingNo ?: shipment.shipmentNo,
            carrierEventId = "customer:${shipment.id}:${sha256(idempotencyKey).take(32)}",
            statusCode = "CUSTOMER_DELIVERED",
            normalizedStatus = NormalizedTrackingStatus.DELIVERED,
            location = null,
            description = reason,
            occurredAt = deliveredAt,
            raw = null,
        )
        applyTrackingEventLocked(order, shipment, event, TrackSource.MANUAL)
        val shipmentId = requireNotNull(shipment.id)
        idempotencyService.record(userId, CUSTOMER_DELIVER_SHIPMENT, idempotencyKey, requestHash, shipmentId)
        entityManager.flush()
        val delivered = shipmentRepository.findById(shipmentId).orElse(null) ?: throw ShipmentNotFoundException()
        return ShipmentDetails(
            shipment = delivered,
            orderNo = order.orderNo,
            items = shipmentItemRepository.findAllByShipment_IdOrderById(shipmentId),
            tracks = shipmentTrackRepository.findAllByShipment_IdOrderByOccurredAtAscCarrierEventIdAsc(shipmentId),
        )
    }

    @Transactional
    override fun handleTrackingEvent(carrierCode: CarrierCode, event: TrackingEvent, source: TrackSource) {
        val carrier = carrierRegistry.find(carrierCode) ?: run {
            logger.warn("Ignoring tracking event for unregistered carrier {}", carrierCode)
            return
        }
        val normalizedTrackingNo = carrier.normalizeTrackingNo(event.trackingNo)
        var matchingShipments = shipmentRepository.findTrackingIdentities(carrierCode, normalizedTrackingNo)
        if (matchingShipments.isEmpty() && source == TrackSource.WEBHOOK && carrier.capabilities.remoteLabel) {
            val hasPendingAssociation = shipmentRepository.countPendingRemoteTrackingAssociations(
                carrierCode,
                ShipmentStatus.LABEL_PENDING,
                activeLabelTaskStatuses,
            ) > 0
            // The label write may commit between the first tracking lookup and the outbox query.
            matchingShipments = shipmentRepository.findTrackingIdentities(carrierCode, normalizedTrackingNo)
            if (matchingShipments.isEmpty() && hasPendingAssociation) throw TrackingAssociationPendingException()
        }
        if (matchingShipments.size > 1) {
            logger.error(
                "Ignoring tracking event {} for ambiguous tracking key {}:{}",
                event.carrierEventId,
                carrierCode,
                sha256(normalizedTrackingNo).take(16),
            )
            return
        }
        val shipmentIdentity = matchingShipments.singleOrNull()
        if (shipmentIdentity == null) {
            logger.warn(
                "Ignoring tracking event {} for unknown shipment {}:{}",
                event.carrierEventId,
                carrierCode,
                sha256(normalizedTrackingNo).take(16),
            )
            return
        }
        val order = orderRepository.lockById(shipmentIdentity.orderId) ?: run {
            logger.error("Shipment {} references missing order {}", shipmentIdentity.shipmentId, shipmentIdentity.orderId)
            return
        }
        val shipment = lockShipment(shipmentIdentity.shipmentId) ?: return
        if (shipment.trackingNoNormalized != normalizedTrackingNo) return
        if (shipment.status == ShipmentStatus.DELETED) {
            if (shipment.hasRemoteLabelEvidence()) {
                // 归档运单继续保留承运商轨迹，供退款和拒付核对实物去向。
                shipmentTrackRepository.insertOnConflictDoNothing(shipmentIdentity.shipmentId, event, source)
                return
            }
            logger.warn(
                "Ignoring tracking event {} for logically deleted shipment {}",
                event.carrierEventId,
                shipment.shipmentNo,
            )
            return
        }
        applyTrackingEventLocked(order, shipment, event, source)
    }

    @Transactional
    override fun reconcileOrderDelivery(orderId: Long) {
        val order = orderRepository.lockById(orderId) ?: return
        reconcileOrderDeliveryLocked(order)
    }

    private fun lockShipment(shipmentId: Long): Shipment? =
        shipmentRepository.findByIdWithoutLock(shipmentId)
            ?.also { entityManager.refresh(it, LockModeType.PESSIMISTIC_WRITE) }

    private fun applyTrackingEventLocked(
        order: OrderEntity,
        shipment: Shipment,
        event: TrackingEvent,
        source: TrackSource,
    ) {
        requireMutableShipment(shipment)
        val shipmentId = requireNotNull(shipment.id)
        val inserted = shipmentTrackRepository.insertOnConflictDoNothing(shipmentId, event, source)
        if (!inserted) return
        // 摘要覆盖走条件 UPDATE，避免乱序旧事件回退 lastTrackAt/status。
        shipmentRepository.updateLastTrackIfNewer(
            shipmentId,
            event.statusCode,
            event.occurredAt,
            event.carrierEventId,
            event.location,
        )

        // CANCEL_PENDING/CANCELLED 是终态，后到轨迹只留痕告警，不复活。
        if (shipment.status in setOf(ShipmentStatus.CANCEL_PENDING, ShipmentStatus.CANCELLED)) {
            logger.warn(
                "Tracking event {} arrived for shipment {} in terminal cancellation state {}",
                event.carrierEventId,
                shipment.shipmentNo,
                shipment.status,
            )
            return
        }

        when (event.normalizedStatus) {
            NormalizedTrackingStatus.IN_TRANSIT -> ensureDispatchedLocked(order, shipment, event.occurredAt)
            NormalizedTrackingStatus.OUT_FOR_DELIVERY -> {
                ensureDispatchedLocked(order, shipment, event.occurredAt)
                shipmentRepository.markOutForDelivery(
                    shipmentId,
                    ShipmentStatus.IN_TRANSIT,
                    ShipmentStatus.OUT_FOR_DELIVERY,
                )
            }
            NormalizedTrackingStatus.DELIVERED -> {
                ensureDispatchedLocked(order, shipment, event.occurredAt)
                val changed = shipmentRepository.markDelivered(
                    shipmentId,
                    listOf(ShipmentStatus.IN_TRANSIT, ShipmentStatus.OUT_FOR_DELIVERY),
                    ShipmentStatus.DELIVERED,
                    at = event.occurredAt,
                )
                if (changed == 1) {
                    eventPublisher.publishInTx(
                        "SHIPMENT",
                        shipmentId,
                        "SHIPMENT_DELIVERED",
                        "{\"shipmentId\":$shipmentId}",
                    )
                }
                // 即使运单此前已 DELIVERED，也要执行聚合，修复历史事务在整单推进前失败的情况。
                reconcileOrderDeliveryLocked(order)
            }
            NormalizedTrackingStatus.EXCEPTION,
            NormalizedTrackingStatus.UNKNOWN,
            -> Unit
        }
    }

    private fun shipmentCreationBlockReason(order: OrderEntity): String? =
        "订单已有历史发货记录，不能重复创建运单".takeIf {
            orderRepository.countHistoricalFulfillmentWithoutDetail(requireNotNull(order.id)) > 0
        }

    private fun dispatchBlockReason(order: OrderEntity): String? {
        dispatchFundingHoldReason(order)?.let { return it }
        if (order.status !in dispatchableOrderStatuses) return "订单状态不允许发货"
        return if (hasUnresolvedShipmentDispute(order, stripeWebhookEventRepository, outboxEventRepository)) {
            "订单存在 Stripe 支付争议，请先在支付任务中核查"
        } else {
            null
        }
    }

    private fun dispatchFundingHoldReason(order: OrderEntity): String? = when {
        order.hasFullShipmentChargeback() -> "订单已全额拒付，不可发货"
        order.hasAlipayShipmentFundingHold() -> "订单支付宝退款尚待处理或核查，不可发货"
        order.hasShipmentRefundHold() -> "订单退款尚待处理或核查，不可发货"
        else -> null
    }

    private fun ensureDispatchedLocked(order: OrderEntity, shipment: Shipment, occurredAt: Instant): Shipment {
        requireMutableShipment(shipment)
        // 已发出的实物仍可签收。退款冲正和订单归档均不应重新推进订单履约状态。
        if (shipment.status in dispatchedShipmentStatuses &&
            (order.status == OrderStatus.DELETED || order.status == OrderStatus.REFUNDED)
        ) return shipment
        dispatchFundingHoldReason(order)?.let {
            if (shipment.status in dispatchedShipmentStatuses) return shipment
            throw ShipmentStatusException(it)
        }
        val shipmentId = requireNotNull(shipment.id)
        val shippedAt = shipment.shippedAt ?: occurredAt
        if (shipment.status == ShipmentStatus.LABEL_CREATED) {
            dispatchBlockReason(order)?.let { throw OrderStatusException(it) }
            // 条件 UPDATE 只接受 LABEL_CREATED → IN_TRANSIT，重复在途事件返回 0 行。
            val changed = shipmentRepository.markInTransit(
                shipmentId,
                ShipmentStatus.LABEL_CREATED,
                ShipmentStatus.IN_TRANSIT,
                shippedAt,
            )
            if (changed != 1) throw ShipmentStatusException("当前运单不可发出")
            val carrier = carrierRegistry.require(shipment.carrierCode)
            if (carrier.capabilities.polling) {
                shipmentRepository.scheduleNextPoll(
                    shipmentId,
                    clock.instant().plusSeconds(logisticsProperties.pollInitialDelaySeconds),
                )
            }
            eventPublisher.publishInTx(
                "SHIPMENT",
                shipmentId,
                "SHIPMENT_DISPATCHED",
                "{\"shipmentId\":$shipmentId}",
            )
        } else if (shipment.status == ShipmentStatus.LABEL_PENDING) {
            throw ShipmentStatusException("请等待承运商生成面单后再发货或登记在途轨迹")
        } else if (shipment.status !in dispatchedShipmentStatuses) {
            throw ShipmentStatusException("当前运单不可发出")
        }

        // OrderRepository.markShipped uses clearAutomatically=true. Flush the shipment first,
        // then reload it if the bulk order update detached the current persistence context.
        entityManager.flush()

        when (orderRepository.findStatusById(requireNotNull(order.id))) {
            OrderStatus.PAID -> {
                if (
                    orderRepository.markShipped(
                        requireNotNull(order.id),
                        OrderStatus.PAID,
                        OrderStatus.SHIPPED,
                        shippedAt,
                    ) == 1
                ) {
                    eventPublisher.publishInTx(
                        "ORDER",
                        requireNotNull(order.id),
                        "SHIPPED",
                        "{\"orderId\":${order.id}}",
                    )
                }
            }
            // 订单已发货/已送达/已完成：轨迹事件（含 webhook 迟到或重复事件）视为幂等 no-op，
            // 不再抛异常。否则 @Transactional 的 handleTrackingEvent 会整体回滚，连带丢弃本次轨迹
            // 记录插入，且 webhook 承运商会据此无限重投。
            OrderStatus.SHIPPED, OrderStatus.DELIVERED, OrderStatus.COMPLETED -> Unit
            else -> throw OrderStatusException("订单状态不允许发出运单")
        }
        return if (entityManager.contains(shipment)) {
            shipment
        } else {
            shipmentRepository.findByIdForUpdate(shipmentId) ?: throw ShipmentNotFoundException()
        }
    }

    private fun reconcileOrderDeliveryLocked(order: OrderEntity) {
        val orderId = requireNotNull(order.id)
        entityManager.flush()
        if (orderRepository.findStatusById(orderId) != OrderStatus.SHIPPED) return
        val summary = fulfillmentQueryRepository.summarize(orderId)
        val fullyAllocated = summary.orderItemCount > 0 &&
            summary.orderItemCount == summary.fullyAllocatedOrderItemCount
        if (!fullyAllocated || summary.nonDeliveredAllocatedShipmentCount != 0L) return
        val deliveredAt = summary.maxAllocatedShipmentDeliveredAt ?: return
        if (
            orderRepository.markDelivered(
                orderId,
                OrderStatus.SHIPPED,
                OrderStatus.DELIVERED,
                deliveredAt,
            ) == 1
        ) {
            eventPublisher.publishInTx("ORDER", orderId, "DELIVERED", "{\"orderId\":$orderId}")
        }
    }

    private fun requireMutableShipment(shipment: Shipment) {
        if (shipment.status == ShipmentStatus.DELETED) {
            throw ShipmentStatusException("已逻辑删除的运单不能再变更状态")
        }
    }

    /** 客户运单入口先校验订单归属，再把跨用户订单与不存在订单区分开。 */
    private fun findCustomerOrder(orderNo: String, userId: Long): OrderEntity {
        orderRepository.findByOrderNoAndCustomerId(orderNo, userId)?.let { return it }
        val order = orderRepository.findByOrderNo(orderNo)
        if (order != null && order.status != OrderStatus.DELETED && order.customerId != userId) {
            throw ForbiddenException("只能访问自己的订单")
        }
        throw OrderNotFoundException()
    }

    private fun replay(
        actorId: Long,
        operation: String,
        key: String,
        requestHash: String,
    ): Long? = idempotencyService.replayShipmentId(actorId, operation, key, requestHash)

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private companion object {
        val logger = LoggerFactory.getLogger(ShipmentServiceImpl::class.java)
        val cancellableStatuses = listOf(ShipmentStatus.LABEL_PENDING, ShipmentStatus.LABEL_CREATED)
        val activeLabelTaskStatuses = listOf(OutboxEvent.Status.PENDING, OutboxEvent.Status.SENT)
        val dispatchableOrderStatuses = setOf(OrderStatus.PAID, OrderStatus.SHIPPED)
        val dispatchedShipmentStatuses = setOf(
            ShipmentStatus.IN_TRANSIT, ShipmentStatus.OUT_FOR_DELIVERY, ShipmentStatus.DELIVERED,
        )
        const val CREATE_SHIPMENT = "CREATE_SHIPMENT"
        const val DISPATCH_SHIPMENT = "DISPATCH_SHIPMENT"
        const val CANCEL_SHIPMENT = "CANCEL_SHIPMENT"
        const val DELIVER_SHIPMENT = "DELIVER_SHIPMENT"
        const val CUSTOMER_DELIVER_SHIPMENT = "CUSTOMER_DELIVER_SHIPMENT"
    }
}

internal fun OrderEntity.hasShipmentRefundHold(): Boolean =
    hasAlipayShipmentFundingHold() || paymentStatus in setOf(
        OrderPaymentStatus.REFUNDING, OrderPaymentStatus.PARTIALLY_REFUNDED, OrderPaymentStatus.REFUNDED,
    )

internal fun OrderEntity.hasFullShipmentChargeback(): Boolean =
    status == OrderStatus.CANCELLED && paymentStatus == OrderPaymentStatus.CANCELLED &&
        cancelReason == STRIPE_CHARGEBACK_LOST

internal fun hasUnresolvedShipmentDispute(
    order: OrderEntity,
    stripeWebhookEvents: StripeWebhookEventRepository,
    outboxEvents: OutboxEventRepository,
): Boolean =
    order.paymentIntentId?.let {
        stripeWebhookEvents.existsByPaymentIntentIdAndEventTypeInAndProcessedAtIsNull(
            it, PaymentDisputeCase.webhookEventTypes,
        )
    } == true || outboxEvents.existsByAggregateTypeAndAggregateIdAndEventTypeAndStatus(
        "ORDER", requireNotNull(order.id), PaymentDisputeCase.EVENT_TYPE, OutboxEvent.Status.NEEDS_REPLAY,
    )
