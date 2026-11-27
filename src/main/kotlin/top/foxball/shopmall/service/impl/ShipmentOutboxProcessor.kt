package top.foxball.shopmall.service.impl

import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.entity.jdbc.CarrierCode
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OrderPaymentStatus
import top.foxball.shopmall.entity.jdbc.OrderStatus
import top.foxball.shopmall.entity.jdbc.OrderShippingAddress
import top.foxball.shopmall.entity.jdbc.ShipmentStatus
import top.foxball.shopmall.handler.CarrierException
import top.foxball.shopmall.handler.ShipmentNotFoundException
import top.foxball.shopmall.handler.ShipmentStatusException
import top.foxball.shopmall.logistics.CancelLabelRequest
import top.foxball.shopmall.logistics.CancelLabelResult
import top.foxball.shopmall.logistics.CarrierRegistry
import top.foxball.shopmall.logistics.LabelRequest
import top.foxball.shopmall.logistics.ShipmentItemSnapshot
import top.foxball.shopmall.repository.OrderRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.ShipmentItemRepository
import top.foxball.shopmall.repository.ShipmentRepository
import top.foxball.shopmall.repository.StripeWebhookEventRepository
import top.foxball.shopmall.service.DomainEventPublisher
import top.foxball.shopmall.service.payMent.stripe.STRIPE_CHARGEBACK_LOST
import java.time.Clock

@Service
class ShipmentOutboxProcessor(
    private val orderRepository: OrderRepository,
    private val shipmentRepository: ShipmentRepository,
    private val shipmentItemRepository: ShipmentItemRepository,
    private val carrierRegistry: CarrierRegistry,
    private val eventPublisher: DomainEventPublisher,
    private val stripeWebhookEvents: StripeWebhookEventRepository,
    private val outboxEvents: OutboxEventRepository,
    transactionManager: PlatformTransactionManager,
    private val clock: Clock,
) {
    private val transactions = TransactionTemplate(transactionManager)

    fun handle(shipmentId: Long, eventType: String) {
        when (eventType) {
            "SHIPMENT_LABEL_REQUESTED" -> createRemoteLabel(shipmentId)
            "SHIPMENT_CANCEL_REQUESTED" -> cancelRemoteLabel(shipmentId)
        }
    }

    private fun createRemoteLabel(shipmentId: Long) {
        val task = transactions.execute {
            val orderId = shipmentRepository.findOrderIdById(shipmentId) ?: return@execute null
            val order = orderRepository.lockById(orderId) ?: throw ShipmentNotFoundException()
            val shipment = shipmentRepository.findByIdForUpdate(shipmentId) ?: return@execute null
            if (order.status == OrderStatus.REFUNDED || order.paymentStatus == OrderPaymentStatus.REFUNDED ||
                paymentCancellationError(shipment.cancelReason) != null
            ) {
                return@execute null
            }
            if (shipment.status in settledLabelStatuses || shipment.status == ShipmentStatus.CANCELLED) {
                return@execute null
            }
            labelFundingHold(order)?.let { throw ShipmentStatusException("${it}，不可创建远程面单") }
            if (shipment.status == ShipmentStatus.LABEL_PENDING) {
                if (order.status !in setOf(OrderStatus.PAID, OrderStatus.SHIPPED)) {
                    throw ShipmentStatusException("订单当前不可创建远程面单")
                }
            }
            if (shipment.status !in setOf(ShipmentStatus.LABEL_PENDING, ShipmentStatus.CANCEL_PENDING)) {
                throw ShipmentStatusException("当前运单不可创建远程面单")
            }
            if (shipment.status == ShipmentStatus.CANCEL_PENDING && shipment.trackingNo != null) {
                return@execute null
            }
            val carrier = carrierRegistry.require(shipment.carrierCode)
            if (!carrier.capabilities.remoteLabel) {
                throw CarrierException("该承运商不支持远程面单")
            }
            LabelTask(
                shipmentNo = shipment.shipmentNo,
                carrierCode = shipment.carrierCode,
                requestedTrackingNo = shipment.trackingNo,
                shippingAddress = shipment.shippingAddress.copySnapshot(),
                items = shipmentItemRepository.findAllByShipment_IdOrderById(shipmentId).map {
                    ShipmentItemSnapshot(it.orderItemId, it.orderItemSnapshot, it.quantity)
                },
            )
        } ?: return

        val carrier = carrierRegistry.require(task.carrierCode)
        val response = carrier.createLabel(
            LabelRequest(
                shipmentNo = task.shipmentNo,
                idempotencyReference = task.shipmentNo,
                requestedTrackingNo = task.requestedTrackingNo,
                shippingAddress = task.shippingAddress,
                items = task.items,
            ),
        )
        val trackingNo = response.trackingNo.trim().takeIf(String::isNotEmpty)
            ?: throw CarrierException("承运商返回了空 trackingNo")
        val normalizedTrackingNo = carrier.normalizeTrackingNo(trackingNo)
        if (trackingNo.length > 64 || normalizedTrackingNo.isBlank() || normalizedTrackingNo.length > 64) {
            throw CarrierException("承运商返回的追踪号必须在 1 到 64 个字符之间")
        }

        transactions.executeWithoutResult {
            val orderId = shipmentRepository.findOrderIdById(shipmentId) ?: return@executeWithoutResult
            val order = orderRepository.lockById(orderId) ?: throw ShipmentNotFoundException()
            val shipment = shipmentRepository.findByIdForUpdate(shipmentId) ?: throw ShipmentNotFoundException()
            val sameTracking = shipment.trackingNoNormalized == normalizedTrackingNo || shipment.trackingNo == trackingNo
            if (shipment.status in settledLabelStatuses ||
                (shipment.status in setOf(ShipmentStatus.CANCEL_PENDING, ShipmentStatus.CANCELLED) && sameTracking)
            ) {
                return@executeWithoutResult
            }
            shipmentRepository.lockTrackingNumber(task.carrierCode, normalizedTrackingNo)
            if (shipmentRepository.findTrackingIdentities(task.carrierCode, normalizedTrackingNo)
                    .any { it.shipmentId != shipmentId }
            ) {
                throw ShipmentStatusException("承运商返回的运单号已绑定到其他运单")
            }
            if (shipment.status == ShipmentStatus.CANCELLED) {
                // 取消可能早于已经发出的制单请求完成。保存真实单号并再次作废承运商面单。
                val cancelReason = shipment.cancelReason ?: return@executeWithoutResult
                shipment.status = ShipmentStatus.CANCEL_PENDING
                shipment.lastTrackError = paymentCancellationError(cancelReason) ?: LATE_LABEL_CANCEL_ERROR
            }
            if (shipment.status !in setOf(ShipmentStatus.LABEL_PENDING, ShipmentStatus.CANCEL_PENDING)) {
                throw ShipmentStatusException("远程面单结果与当前运单状态冲突")
            }
            val wasLabelPending = shipment.status == ShipmentStatus.LABEL_PENDING
            if (wasLabelPending &&
                (labelFundingHold(order) != null || order.status !in setOf(OrderStatus.PAID, OrderStatus.SHIPPED))
            ) {
                shipment.status = ShipmentStatus.CANCEL_PENDING
                shipment.cancelReason = LABEL_FUNDING_HOLD_CANCEL_REASON
                shipment.lastTrackError = LABEL_FUNDING_HOLD_CANCEL_ERROR
            }
            // 条件 UPDATE 只接受 LABEL_PENDING → LABEL_CREATED，回填承运商最终单号与面单信息。
            if (shipment.status == ShipmentStatus.LABEL_PENDING) {
                val changed = shipmentRepository.markLabelCreated(
                    shipmentId,
                    ShipmentStatus.LABEL_PENDING,
                    ShipmentStatus.LABEL_CREATED,
                    trackingNo = trackingNo,
                    normalized = normalizedTrackingNo,
                    labelUrl = response.labelUrl,
                    trackingUrl = carrier.trackingUrl(trackingNo),
                )
                if (changed != 1) throw ShipmentStatusException("当前运单不可创建远程面单")
                eventPublisher.publishInTx(
                    "SHIPMENT",
                    shipmentId,
                    "SHIPMENT_LABEL_CREATED",
                    "{\"shipmentId\":$shipmentId}",
                )
            } else {
                // CANCEL_PENDING：面单已成功创建但运单已进入取消流程，仍记录承运商返回的单号，然后立即走取消面单流程，不恢复 LABEL_CREATED。
                shipment.trackingNo = trackingNo
                shipment.trackingNoNormalized = normalizedTrackingNo
                if (shipment.cancelReason != LABEL_FUNDING_HOLD_CANCEL_REASON) {
                    shipment.carrierLabelUrl = response.labelUrl
                    shipment.trackingUrl = carrier.trackingUrl(trackingNo)
                }
                // 面单回填后补发取消事件，确保即使原 SHIPMENT_CANCEL_REQUESTED 已被 ACK，cancelRemoteLabel 仍会被驱动去作废承运商侧面单并释放行项。
                // cancelRemoteLabel 幂等：仅当 status==CANCEL_PENDING 才推进，重复触发安全。
                eventPublisher.publishInTx(
                    "SHIPMENT",
                    shipmentId,
                    "SHIPMENT_CANCEL_REQUESTED",
                    "{\"shipmentId\":$shipmentId}",
                )
            }
        }
    }

    private fun labelFundingHold(order: OrderEntity): String? = when {
        order.hasShipmentRefundHold() || order.hasFullShipmentChargeback() -> "订单退款或资金争议尚待处理"
        hasUnresolvedShipmentDispute(order, stripeWebhookEvents, outboxEvents) -> "订单存在 Stripe 支付争议"
        else -> null
    }

    private fun cancelRemoteLabel(shipmentId: Long) {
        val task = transactions.execute {
            val shipment = shipmentRepository.findById(shipmentId).orElse(null) ?: return@execute null
            if (shipment.status in setOf(ShipmentStatus.CANCELLED, ShipmentStatus.DELETED)) return@execute null
            if (shipment.status != ShipmentStatus.CANCEL_PENDING) {
                throw ShipmentStatusException("当前运单不在远程取消状态")
            }
            val carrier = carrierRegistry.require(shipment.carrierCode)
            if (!carrier.capabilities.remoteLabel) {
                throw CarrierException("该承运商不支持远程面单取消")
            }
            val paymentCancellation = paymentCancellationError(shipment.cancelReason) != null
            if (!paymentCancellation && shipment.trackingNo == null) return@execute null
            val lateLabelCancellation = shipment.lastTrackError == LATE_LABEL_CANCEL_ERROR
            val attemptReference = if ((paymentCancellation || lateLabelCancellation) && shipment.trackingNo != null) {
                "cancel:${shipment.shipmentNo}:${shipment.trackingNo}"
            } else {
                "cancel:${shipment.shipmentNo}"
            }
            CancelTask(shipment.shipmentNo, shipment.carrierCode, shipment.trackingNo, attemptReference)
        } ?: return

        val carrier = carrierRegistry.require(task.carrierCode)
        when (
            carrier.cancelLabel(
                CancelLabelRequest(
                    shipmentNo = task.shipmentNo,
                    trackingNo = task.trackingNo,
                    idempotencyReference = task.attemptReference,
                ),
            )
        ) {
            CancelLabelResult.RETRYABLE_FAILURE -> throw CarrierException("承运商暂时无法取消面单")
            CancelLabelResult.CANCELLED_OR_NOT_FOUND -> Unit
        }

        transactions.executeWithoutResult {
            val orderId = shipmentRepository.findOrderIdById(shipmentId) ?: return@executeWithoutResult
            orderRepository.lockById(orderId) ?: throw ShipmentNotFoundException()
            val shipment = shipmentRepository.findByIdForUpdate(shipmentId) ?: throw ShipmentNotFoundException()
            if (shipment.status in setOf(ShipmentStatus.CANCELLED, ShipmentStatus.DELETED)) {
                return@executeWithoutResult
            }
            if (shipment.status != ShipmentStatus.CANCEL_PENDING) {
                throw ShipmentStatusException("远程取消结果与当前运单状态冲突")
            }
            // 单号在本次取消请求发出后回填，由回填事务创建的取消任务处理实际面单。
            if (shipment.trackingNo != task.trackingNo) return@executeWithoutResult
            val pendingError = paymentCancellationError(shipment.cancelReason)
            if (pendingError != null && shipment.lastTrackError == pendingError) {
                shipment.lastTrackError = null
            }
            val lateLabelCancellation = shipment.lastTrackError == LATE_LABEL_CANCEL_ERROR
            if (lateLabelCancellation) shipment.lastTrackError = null
            // 条件 UPDATE：CANCEL_PENDING → CANCELLED；随后在同一事务内释放 ALLOCATED 行项。
            val changed = shipmentRepository.markCancelledFromPending(
                shipmentId,
                ShipmentStatus.CANCEL_PENDING,
                ShipmentStatus.CANCELLED,
            )
            if (changed != 1) throw ShipmentStatusException("远程取消结果与当前运单状态冲突")
            val released = shipmentItemRepository.releaseAllocatedByShipmentId(
                shipmentId,
                clock.instant(),
                shipment.cancelReason ?: "REMOTE_LABEL_CANCELLED",
            )
            if (released == 0 && pendingError == null && !lateLabelCancellation) {
                throw ShipmentStatusException("远程取消未释放任何运单商品")
            }
            eventPublisher.publishInTx(
                "SHIPMENT",
                shipmentId,
                "SHIPMENT_CANCELLED",
                "{\"shipmentId\":$shipmentId}",
            )
        }
    }

    private fun paymentCancellationError(cancelReason: String?): String? = when (cancelReason) {
        PaymentInventoryService.REFUND_CANCEL_REASON -> PaymentInventoryService.REFUND_CANCEL_ERROR
        STRIPE_CHARGEBACK_LOST -> "全额拒付，待确认承运商面单已作废"
        LABEL_FUNDING_HOLD_CANCEL_REASON -> LABEL_FUNDING_HOLD_CANCEL_ERROR
        else -> null
    }

    private companion object {
        const val LABEL_FUNDING_HOLD_CANCEL_REASON = "REMOTE_LABEL_FUNDING_HOLD"
        const val LABEL_FUNDING_HOLD_CANCEL_ERROR = "订单暂停发货，待确认承运商面单已作废"
        const val LATE_LABEL_CANCEL_ERROR = "取消完成前创建的远程面单待作废"
        val settledLabelStatuses = setOf(
            ShipmentStatus.LABEL_CREATED,
            ShipmentStatus.IN_TRANSIT,
            ShipmentStatus.OUT_FOR_DELIVERY,
            ShipmentStatus.DELIVERED,
            ShipmentStatus.DELETED,
        )
    }

    private data class LabelTask(
        val shipmentNo: String,
        val carrierCode: CarrierCode,
        val requestedTrackingNo: String?,
        val shippingAddress: OrderShippingAddress,
        val items: List<ShipmentItemSnapshot>,
    )

    private data class CancelTask(
        val shipmentNo: String,
        val carrierCode: CarrierCode,
        val trackingNo: String?,
        val attemptReference: String,
    )
}
