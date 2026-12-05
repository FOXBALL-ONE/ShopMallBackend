package top.foxball.shopmall.service

import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType
import jakarta.persistence.PersistenceException
import top.foxball.shopmall.entity.jdbc.SettlementBatch
import top.foxball.shopmall.entity.jdbc.SettlementLine
import tools.jackson.databind.json.JsonMapper
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.entity.jdbc.OrderEntity
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.repository.OutboxEventRepository
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.HexFormat

data class SettlementTotals(
    val currency: String,
    val localReceipts: BigDecimal, val localRefunds: BigDecimal,
    val channelReceipts: BigDecimal, val channelRefunds: BigDecimal,
    val fees: BigDecimal, val net: BigDecimal,
)

data class SettlementBatchView(
    val id: String, val importedBy: Long, val importedAt: LocalDateTime,
    val transactionCount: Int, val differenceCount: Int, val totals: List<SettlementTotals>,
)

@Service
class SettlementService(
    private val em: EntityManager,
    private val outbox: OutboxEventRepository,
    private val access: AdminAccessService,
    private val clock: Clock,
    manager: PlatformTransactionManager,
) {
    private val mapper = JsonMapper.builder().findAndAddModules().build()
    private val snapshot = TransactionTemplate(manager).apply {
        isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
    }

    private data class Key(val kind: String, val payment: String, val refund: String)
    private data class Channel(val currency: String, val gross: BigDecimal, val fee: BigDecimal, val net: BigDecimal)
    private data class Local(val order: String, val currency: String, val gross: BigDecimal?, val uncertain: Boolean = false)

    fun importStatement(adminId: Long, provider: String, day: LocalDate, csv: String): String {
        access.requireAdmin(adminId)
        if (provider !in setOf("stripe", "alipay")) throw ParamErrorException("渠道须为 stripe 或 alipay")
        if (csv.length > 1_000_000) throw ParamErrorException("脱敏账单最多 100 万字符")
        val rows = csv.trim().removePrefix("\uFEFF").lineSequence().iterator()
        if (!rows.hasNext() || rows.next() != HEADER) throw ParamErrorException("账单表头须为 $HEADER")
        val channel = mutableMapOf<Key, Channel>()
        var number = 1
        for (row in rows) {
            number++
            if (number > 5001) throw ParamErrorException("单个账期最多导入 5000 行")
            val cells = row.split(',').map(String::trim)
            if (cells.size != 8 || cells[0] != day.toString() || cells[1] !in setOf("PAYMENT", "REFUND", "REVERSAL") ||
                !REFERENCE.matches(cells[2]) || (cells[1] != "PAYMENT" && !REFERENCE.matches(cells[3])) ||
                (cells[1] == "PAYMENT" && cells[3].isNotEmpty()) || !CURRENCY.matches(cells[4]) ||
                cells.drop(5).any { !MONEY.matches(it) }
            ) throw ParamErrorException("第 ${number} 行须符合所选账日、交易类型、编号、三位大写币种和最多两位小数的金额格式")
            val key = Key(cells[1], cells[2], cells[3])
            val entry = Channel(cells[4], cells[5].toBigDecimal().setScale(2), cells[6].toBigDecimal().setScale(2), cells[7].toBigDecimal().setScale(2))
            if (entry.gross.signum() != (if (key.kind == "REFUND") -1 else 1)) {
                throw ParamErrorException("第 ${number} 行收款和退款冲正总额须为正数，退款总额须为负数")
            }
            val previous = channel.putIfAbsent(key, entry)
            if (previous != null && previous != entry) throw ParamErrorException("第 ${number} 行的交易编号重复且金额或币种不同")
        }

        var batchId: String? = null
        try {
            return requireNotNull(snapshot.execute {
                access.requireAdminForUpdate(adminId)
                val start = day.atStartOfDay().toInstant(ZoneOffset.UTC)
                val end = day.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC)
                val local = mutableMapOf<Key, Local>()
                val paid = em.createQuery(
                    "from OrderEntity o where coalesce(o.paymentProvider,'stripe') = :provider and o.paidAt >= :start and o.paidAt < :end " +
                        "and not exists (select 1 from OutboxEvent e where e.aggregateType='ORDER' and e.aggregateId=o.id " +
                        "and e.eventType in ('${PaymentSettlementEvidence.RECEIPT}', '${PaymentSettlementEvidence.UNDATED_RECEIPT}'))",
                    OrderEntity::class.java,
                ).setParameter("provider", provider).setParameter("start", start).setParameter("end", end).resultList
                for (order in paid) {
                    val ref = if (provider == "stripe") order.paymentIntentId else order.alipayTradeNo
                    local[Key("PAYMENT", ref ?: "@order-${order.id}", "")] =
                        Local(order.orderNo, order.currency, order.totalAmount, ref == null)
                }
                val evidence = em.createQuery(
                    "select e,o from OutboxEvent e join OrderEntity o on e.aggregateId=o.id " +
                        "where e.aggregateType='ORDER' and e.eventType in :types and " +
                        "coalesce(o.paymentProvider,'stripe')=:provider and e.acknowledgedAt>=:start and e.acknowledgedAt<:end " +
                        "and (e.eventType<>'${PaymentSettlementEvidence.UNDATED_RECEIPT}' or not exists " +
                        "(select 1 from OutboxEvent dated where dated.aggregateType='ORDER' and dated.aggregateId=o.id " +
                        "and dated.eventType='${PaymentSettlementEvidence.RECEIPT}'))",
                    Array<Any>::class.java,
                ).setParameter("types", listOf(
                    PaymentSettlementEvidence.RECEIPT, PaymentSettlementEvidence.UNDATED_RECEIPT, PaymentSettlementEvidence.REFUND_REVERSAL,
                ))
                    .setParameter("provider", provider).setParameter("start", start).setParameter("end", end).resultList
                for ((eventValue, orderValue) in evidence) {
                    val event = eventValue as OutboxEvent
                    val order = orderValue as OrderEntity
                    val entry = PaymentSettlementEvidence.decode(event)
                    val undated = event.eventType == PaymentSettlementEvidence.UNDATED_RECEIPT
                    val kind = if (event.eventType == PaymentSettlementEvidence.REFUND_REVERSAL) "REVERSAL" else "PAYMENT"
                    val paymentRef = entry?.paymentRef ?: "@event-${event.id}"
                    val key = Key(kind, if (undated) "@observed-${order.id}" else paymentRef, entry?.refundRef.orEmpty())
                    val record = Local(
                        order.orderNo, entry?.amount?.currency ?: order.currency,
                        entry?.amount?.value?.takeUnless { undated }, entry == null || undated,
                    )
                    val previous = local.putIfAbsent(key, record)
                    if (previous != null && previous != record) local[key] = record.copy(gross = null, uncertain = true)
                }

                // 退款以本地确认流水入账时间归期，外盒的后续投递、重放时间不参与归期。
                val posted = em.createQuery(
                    "select e,o from OutboxEvent e join OrderEntity o on e.aggregateId=o.id " +
                        "where e.aggregateType='ORDER' and e.eventType='REFUND_CONFIRMED' and " +
                        "coalesce(o.paymentProvider,'stripe')=:provider and e.createdAt>=:start and e.createdAt<:end",
                    Array<Any>::class.java,
                ).setParameter("provider", provider).setParameter("start", start).setParameter("end", end).resultList
                for ((eventValue, orderValue) in posted) {
                    val event = eventValue as OutboxEvent
                    val order = orderValue as OrderEntity
                    val refund = runCatching {
                        PaymentRefundNoticeCodec.decodeForDelivery(event.payload, event.aggregateId, event.eventType).refund
                    }.getOrNull()
                    val key = Key("REFUND", refund?.providerPaymentId ?: "@order-${order.id}", refund?.providerRefundId ?: "@event-${event.id}")
                    val record = Local(order.orderNo, refund?.amount?.currency ?: order.currency, refund?.amount?.value?.negate(), refund == null)
                    val previous = local.putIfAbsent(key, record)
                    if (previous != null && previous != record) local[key] = record.copy(uncertain = true)
                }
                // 老订单可能只有累计值。仅列出缺少逐笔依据的余额，不能拿累计值匹配某一笔退款。
                val legacy = em.createQuery(
                    "from OrderEntity o where coalesce(o.paymentProvider,'stripe')=:provider and o.refundedAmount>0 " +
                        "and ((o.refundedAt>=:start and o.refundedAt<:end) or " +
                        "(o.refundedAt is null and coalesce(o.paidAt,o.createdAt)>=:fallbackStart and " +
                        "coalesce(o.paidAt,o.createdAt)<:fallbackEnd))", OrderEntity::class.java,
                ).setParameter("provider", provider).setParameter("start", day.atStartOfDay())
                    .setParameter("end", day.plusDays(1).atStartOfDay())
                    .setParameter("fallbackStart", start).setParameter("fallbackEnd", end).resultList
                for (order in legacy) {
                    val id = requireNotNull(order.id)
                    val reversed = if (provider == "stripe") {
                        outbox.findAllByAggregateTypeAndAggregateIdAndEventType("ORDER", id, PaymentSettlementEvidence.REFUND_REVERSAL)
                            .mapNotNull(PaymentSettlementEvidence::decode)
                            .map { it.paymentRef to it.refundRef }.toSet()
                    } else emptySet()
                    val known = outbox.findRefundConfirmationPayloads(id).mapNotNull {
                        runCatching { PaymentRefundNoticeCodec.decodeForDelivery(it, id, "REFUND_CONFIRMED").refund }.getOrNull()
                    }.filter { it.amount.currency == order.currency && (it.providerPaymentId to it.providerRefundId) !in reversed }
                        .distinctBy { it.providerRefundId }.sumOf { it.amount.value }
                    if (known < order.refundedAmount) {
                        local[Key("REFUND", "@order-$id", "@balance")] =
                            Local(order.orderNo, order.currency, (known - order.refundedAmount).takeIf { order.refundedAt != null }, true)
                    }
                }

                val keys = (channel.keys + local.keys).sortedWith(compareBy(Key::kind, Key::payment, Key::refund))
                val digest = MessageDigest.getInstance("SHA-256")
                digest.update("$provider|$day\n".toByteArray())
                for (key in keys) {
                    digest.update("$key|${channel[key]}|${local[key]}\n".toByteArray())
                }
                val id = HexFormat.of().formatHex(digest.digest())
                batchId = id
                if (em.find(SettlementBatch::class.java, id) != null) return@execute id
                val totals = (local.values.map { it.currency } + channel.values.map { it.currency }).toSortedSet().map { currency ->
                    val book = local.filterValues { it.currency == currency }
                    val bill = channel.filterValues { it.currency == currency }
                    SettlementTotals(currency,
                        book.filterKeys { it.kind == "PAYMENT" }.values.mapNotNull { it.gross }.sumOf { it },
                        book.filterKeys { it.kind != "PAYMENT" }.values.mapNotNull { it.gross }.sumOf { -it },
                        bill.filterKeys { it.kind == "PAYMENT" }.values.sumOf { it.gross },
                        bill.filterKeys { it.kind != "PAYMENT" }.values.sumOf { -it.gross },
                        bill.values.sumOf { it.fee }, bill.values.sumOf { it.net })
                }
                val batch = SettlementBatch(id, provider, day, adminId, LocalDateTime.now(clock), keys.size,
                    differenceCount = 0, currencyTotals = mapper.writeValueAsString(totals))
                val lines = keys.map { key ->
                    val bill = channel[key]
                    val book = local[key]
                    val issues = buildList {
                        if (bill == null) add("LOCAL_ONLY")
                        if (book == null) add("CHANNEL_ONLY")
                        if (book?.uncertain == true) add("LOCAL_UNVERIFIED")
                        if (bill != null && book != null) {
                            if (bill.currency != book.currency) add("CURRENCY")
                            if (book.gross != null && bill.gross.compareTo(book.gross) != 0) add("AMOUNT")
                        }
                        if (bill != null && bill.net.compareTo(bill.gross - bill.fee) != 0) add("NET")
                    }
                    SettlementLine(batch = batch, kind = key.kind, paymentRef = key.payment, refundRef = key.refund,
                        orderNo = book?.order, localCurrency = book?.currency, localGross = book?.gross,
                        channelCurrency = bill?.currency, channelGross = bill?.gross, channelFee = bill?.fee,
                        channelNet = bill?.net, difference = issues.joinToString(","))
                }
                batch.differenceCount = lines.count { it.difference.isNotEmpty() }
                em.persist(batch)
                em.flush()
                lines.forEach(em::persist)
                id
            })
        } catch (ex: RuntimeException) {
            if (ex !is DataAccessException && ex !is PersistenceException) throw ex
            // 输掉并发插入的事务已回滚，只有完整摘要相同且已提交的批次可作为重试结果。
            return batchId?.takeIf { em.find(SettlementBatch::class.java, it) != null } ?: throw ex
        }
    }

    fun history(provider: String, day: LocalDate): List<SettlementBatchView> = em.createQuery(
        "from SettlementBatch b where b.provider=:provider and b.businessDay=:day order by b.importedAt desc,b.id",
        SettlementBatch::class.java,
    ).setParameter("provider", provider).setParameter("day", day).setMaxResults(100).resultList.map {
        SettlementBatchView(it.id, it.importedBy, it.importedAt, it.transactionCount, it.differenceCount,
            mapper.readValue(it.currencyTotals, Array<SettlementTotals>::class.java).toList())
    }

    fun outstanding(id: String): Long = em.createQuery(
        "select count(l) from SettlementLine l where l.batch.id=:id and l.difference <> '' and l.resolvedAt is null",
        Long::class.javaObjectType,
    ).setParameter("id", id).singleResult

    fun lines(id: String, page: Int, differencesOnly: Boolean): List<SettlementLine> {
        if (page !in 0..1000000) throw ParamErrorException("页码须为 0 至 1000000")
        if (em.find(SettlementBatch::class.java, id) == null) throw ParamErrorException("找不到日结批次")
        val filter = if (differencesOnly) " and l.difference <> ''" else ""
        return em.createQuery("from SettlementLine l where l.batch.id=:id $filter order by l.id", SettlementLine::class.java)
            .setParameter("id", id).setFirstResult(page * 50).setMaxResults(50).resultList
    }

    @Transactional
    fun resolve(adminId: Long, id: Long, reason: String) {
        access.requireAdminForUpdate(adminId)
        val note = reason.trim()
        if (note.length !in 5..300) throw ParamErrorException("处置说明须为 5 至 300 个字符")
        val line = em.find(SettlementLine::class.java, id, LockModeType.PESSIMISTIC_WRITE)
            ?: throw ParamErrorException("找不到日结明细")
        if (line.difference.isEmpty()) throw ParamErrorException("仅可处置有差异的日结明细")
        if (line.resolvedAt != null) {
            if (line.resolvedBy == adminId && line.resolution == note) return
            throw ParamErrorException("此差异已有处置记录，请刷新查看")
        }
        line.resolvedBy = adminId
        line.resolvedAt = LocalDateTime.now(clock)
        line.resolution = note
    }

    companion object {
        const val HEADER = "day,kind,payment_ref,refund_ref,currency,gross,fee,net"
        private val REFERENCE = Regex("[A-Za-z0-9_-]{1,128}")
        private val CURRENCY = Regex("[A-Z]{3}")
        private val MONEY = Regex("-?(0|[1-9][0-9]{0,11})(\\.[0-9]{1,2})?")
    }
}
