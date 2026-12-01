package top.foxball.shopmall.service.impl

import org.springframework.data.domain.Page
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
import org.springframework.data.jpa.domain.Specification
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue
import top.foxball.shopmall.entity.jdbc.OutboxEvent
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductStockAdjustment
import top.foxball.shopmall.handler.IdempotencyConflictException
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.OutboxEventRepository
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.ProductTypeRepository
import top.foxball.shopmall.repository.ProductStockAdjustmentRepository
import top.foxball.shopmall.repository.ShoppingCartRepository
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.AdminProductService
import top.foxball.shopmall.service.AdminProductListSummary
import top.foxball.shopmall.service.AdminProductVariantSummary
import top.foxball.shopmall.service.OrderStockMovement
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDateTime

@Service
@Transactional(readOnly = true)
class AdminProductServiceImpl(
    private val productRepository: ProductRepository,
    private val variantRepository: ProductVariantRepository,
    private val orderItemRepository: OrderItemRepository,
    private val stockAdjustmentRepository: ProductStockAdjustmentRepository,
    private val productTypeRepository: ProductTypeRepository,
    private val shoppingCartRepository: ShoppingCartRepository,
    private val adminAccessService: AdminAccessService,
    private val outboxRepository: OutboxEventRepository,
) : AdminProductService {
    private val stockOperationMapper = JsonMapper.builder().build()

    override fun list(
        productType: String?,
        status: Product.Status?,
        deleted: Boolean?,
        keyword: String?,
        lowStock: Boolean,
        lowStockThreshold: Int,
        sortBy: AdminProductService.SortBy,
        ascending: Boolean,
        page: Int,
        size: Int,
    ): Page<AdminProductListSummary> {
        if (page < 0 || size !in 1..100) throw ParamErrorException("分页参数无效")
        val normalizedType = productType?.trim()?.uppercase()?.takeIf(String::isNotEmpty)
        val normalizedKeyword = keyword?.trim()?.lowercase()?.takeIf(String::isNotEmpty)
        val specification = Specification<Product> { root, query, criteriaBuilder ->
            val predicates = mutableListOf<jakarta.persistence.criteria.Predicate>()
            if (normalizedType != null) {
                predicates += criteriaBuilder.equal(root.get<ProductType>("productType").get<String>("code"), normalizedType)
            }
            if (status != null) predicates += criteriaBuilder.equal(root.get<Product.Status>("status"), status)
            if (deleted != null) {
                predicates += if (deleted) criteriaBuilder.isNotNull(root.get<LocalDateTime>("deletedAt"))
                else criteriaBuilder.isNull(root.get<LocalDateTime>("deletedAt"))
            }
            if (normalizedKeyword != null) {
                predicates += criteriaBuilder.like(criteriaBuilder.lower(root.get("name")), "%$normalizedKeyword%")
            }
            if (lowStock) {
                predicates += criteriaBuilder.equal(root.get<Product.Status>("status"), Product.Status.ACTIVE)
                predicates += criteriaBuilder.isNull(root.get<LocalDateTime>("deletedAt"))
                val lowStockVariant = query.subquery(Long::class.javaObjectType)
                val variantRoot = lowStockVariant.from(ProductVariant::class.java)
                lowStockVariant.select(variantRoot.get("id")).where(
                    criteriaBuilder.equal(variantRoot.get<Product>("product"), root),
                    criteriaBuilder.equal(variantRoot.get<ProductVariant.Status>("status"), ProductVariant.Status.ACTIVE),
                    criteriaBuilder.lessThanOrEqualTo(variantRoot.get("warehouseVolume"), lowStockThreshold),
                )
                predicates += criteriaBuilder.exists(lowStockVariant)
            }
            if (query.resultType != java.lang.Long::class.java && query.resultType != Long::class.javaPrimitiveType) {
                val primaryOrder = when (sortBy) {
                    AdminProductService.SortBy.NAME -> {
                        val expression = criteriaBuilder.lower(root.get<String>("name"))
                        if (ascending) criteriaBuilder.asc(expression) else criteriaBuilder.desc(expression)
                    }
                    AdminProductService.SortBy.CREATED_AT -> {
                        val expression = root.get<LocalDateTime>("createdAt")
                        if (ascending) criteriaBuilder.asc(expression) else criteriaBuilder.desc(expression)
                    }
                    AdminProductService.SortBy.UPDATED_AT -> {
                        val expression = root.get<LocalDateTime>("updatedAt")
                        if (ascending) criteriaBuilder.asc(expression) else criteriaBuilder.desc(expression)
                    }
                    AdminProductService.SortBy.PRICE -> {
                        val aggregate = query.subquery(BigDecimal::class.java)
                        val variantRoot = aggregate.from(ProductVariant::class.java)
                        aggregate.select(criteriaBuilder.min(variantRoot.get("price")))
                            .where(criteriaBuilder.equal(variantRoot.get<Product>("product"), root))
                        if (ascending) criteriaBuilder.asc(aggregate) else criteriaBuilder.desc(aggregate)
                    }
                    AdminProductService.SortBy.STOCK -> {
                        val aggregate = query.subquery(Long::class.javaObjectType)
                        val variantRoot = aggregate.from(ProductVariant::class.java)
                        aggregate.select(criteriaBuilder.sumAsLong(variantRoot.get("warehouseVolume")))
                            .where(criteriaBuilder.equal(variantRoot.get<Product>("product"), root))
                        if (ascending) criteriaBuilder.asc(aggregate) else criteriaBuilder.desc(aggregate)
                    }
                    AdminProductService.SortBy.SALES -> {
                        val aggregate = query.subquery(Long::class.javaObjectType)
                        val variantRoot = aggregate.from(ProductVariant::class.java)
                        aggregate.select(criteriaBuilder.sum(variantRoot.get<Long>("salesVolume")))
                            .where(criteriaBuilder.equal(variantRoot.get<Product>("product"), root))
                        if (ascending) criteriaBuilder.asc(aggregate) else criteriaBuilder.desc(aggregate)
                    }
                }
                val idOrder = if (ascending) criteriaBuilder.asc(root.get<Long>("id")) else criteriaBuilder.desc(root.get<Long>("id"))
                query.orderBy(primaryOrder, idOrder)
            }
            criteriaBuilder.and(*predicates.toTypedArray())
        }
        val products = productRepository.findAll(specification, PageRequest.of(page, size))
        val productIds = products.content.map { requireNotNull(it.id) }
        if (productIds.isEmpty()) return PageImpl(emptyList(), products.pageable, products.totalElements)
        val rows = productRepository.findListRowsByIds(productIds).associateBy { it.id }
        val images = productRepository.findImageSummariesByProductIds(productIds).groupBy { it.productId }
        val variants = variantRepository.findAdminListRowsByProductIds(productIds).groupBy { it.productId }
        val aggregates = variantRepository.findListAggregatesByProductIds(productIds, lowStockThreshold = lowStockThreshold)
            .associateBy { it.productId }
        return products.map { product ->
            val id = requireNotNull(product.id)
            val row = rows[id] ?: error("商品列表投影缺少商品 $id")
            val aggregate = aggregates[id]
            AdminProductListSummary(
                id = row.id,
                version = row.version,
                productType = row.productType,
                productTypeId = row.productTypeId,
                categoryId = row.categoryId,
                name = row.name,
                status = row.status,
                deletedAt = row.deletedAt,
                images = images[id].orEmpty().map { image ->
                    top.foxball.shopmall.entity.jdbc.ProductImage(image.imageUrl, image.altText, image.primary)
                },
                videoUrl = row.videoUrl,
                score = row.score,
                variantCount = aggregate?.variantCount ?: 0L,
                activeVariantCount = aggregate?.activeVariantCount ?: 0L,
                minimumPrice = aggregate?.minimumPrice,
                totalStock = aggregate?.totalStock ?: 0L,
                totalSales = aggregate?.totalSales ?: 0L,
                lowStockVariantCount = aggregate?.lowStockVariantCount ?: 0L,
                variants = variants[id].orEmpty().map { variant ->
                    AdminProductVariantSummary(
                        id = variant.id,
                        sku = variant.sku,
                        size = variant.size,
                        color = variant.color,
                        price = variant.price,
                        warehouseVolume = variant.warehouseVolume,
                        salesVolume = variant.salesVolume,
                        displayOrder = variant.displayOrder,
                        status = variant.status,
                        optionSignature = variant.optionSignature,
                    )
                },
                createdAt = row.createdAt,
                updatedAt = row.updatedAt,
            )
        }
    }

    @Transactional
    override fun updateStatus(id: Long, status: Product.Status): Product.Status? {
        val product = productRepository.findByIdForUpdate(id) ?: return null
        if (product.deletedAt != null) throw ParamErrorException("已删除商品需先恢复")
        if (status == Product.Status.ACTIVE &&
            variantRepository.countByProduct_IdAndStatus(id, ProductVariant.Status.ACTIVE) == 0L
        ) {
            throw ParamErrorException("上架商品至少需要一个启用 SKU")
        }
        product.status = status
        product.markUpdated()
        return status
    }

    @Transactional
    override fun updateStatuses(ids: Collection<Long>, status: Product.Status): Int {
        val distinct = ids.distinct()
        val products = productRepository.findAllByIdForUpdate(distinct)
        if (products.size != distinct.size) throw ParamErrorException("包含不存在的商品")
        if (products.any { it.deletedAt != null }) throw ParamErrorException("包含已删除商品")
        if (status == Product.Status.ACTIVE && products.any {
                variantRepository.countByProduct_IdAndStatus(requireNotNull(it.id), ProductVariant.Status.ACTIVE) == 0L
            }
        ) {
            throw ParamErrorException("上架商品至少需要一个启用 SKU")
        }
        products.forEach {
            it.status = status
            it.markUpdated()
        }
        return products.size
    }

    @Transactional
    override fun softDelete(ids: Collection<Long>): Int {
        val distinct = ids.distinct()
        val products = productRepository.findAllByIdForUpdate(distinct)
        if (products.size != distinct.size) throw ParamErrorException("包含不存在的商品")
        val changed = products.filter { it.deletedAt == null }
        if (changed.isNotEmpty()) {
            val productIds = changed.mapNotNull(Product::id)
            shoppingCartRepository.lockCartIdsByProductIdsForUpdate(productIds)
            productRepository.deleteCartItemsForProducts(productIds)
        }
        changed.forEach {
            it.status = Product.Status.INACTIVE
            it.deletedAt = LocalDateTime.now()
            it.markUpdated()
        }
        return changed.size
    }

    @Transactional
    override fun permanentlyDelete(ids: Collection<Long>): Int {
        val distinct = ids.distinct().sorted()
        if (distinct.isEmpty()) return 0
        val typeIds = distinct.map { productRepository.findProductTypeIdById(it) ?: throw ParamErrorException("包含不存在的商品") }
        typeIds.distinct().sorted().forEach {
            productTypeRepository.findByIdForUpdate(it) ?: throw ParamErrorException("商品类型不存在")
        }
        val products = productRepository.findAllByIdForUpdate(distinct)
        if (products.size != distinct.size || products.any { it.deletedAt == null }) throw ParamErrorException("永久删除只能包含已删除商品")
        // 商品类型、商品、SKU 依次加锁。在商品和 SKU 锁内检查订单引用。
        val variantIds = variantRepository.findAllByProductIdsForUpdate(distinct).map { requireNotNull(it.id) }
        if (orderItemRepository.existsByProductIdIn(distinct) ||
            (variantIds.isNotEmpty() && orderItemRepository.existsByVariantIdIn(variantIds))
        ) {
            throw ParamErrorException("商品或 SKU 已被历史订单引用，只能保留已删除状态，不能永久删除")
        }
        shoppingCartRepository.lockCartIdsByProductIdsForUpdate(distinct)
        productRepository.deleteCartItemsForProducts(distinct)
        productRepository.deleteReviewsForProducts(distinct)
        productRepository.deleteAll(products)
        return products.size
    }

    @Transactional
    override fun restore(id: Long): Product.Status? {
        val product = productRepository.findByIdForUpdate(id) ?: return null
        if (product.deletedAt == null) throw ParamErrorException("商品未处于已删除状态")
        product.status = Product.Status.INACTIVE
        product.deletedAt = null
        product.markUpdated()
        return product.status
    }

    @Transactional
    override fun restore(ids: Collection<Long>): Int = ids.distinct().sorted().count { restore(it) != null }

    @Transactional
    override fun adjustStock(variantId: Long, adjustment: Int, reason: String, operatorId: Long, operationKey: String): Int? =
        applyStockAdjustment(listOf(variantId), adjustment, reason, operatorId, operationKey, allowMissingVariant = true)[variantId]

    @Transactional
    override fun adjustStocks(
        variantIds: Collection<Long>,
        adjustment: Int,
        reason: String,
        operatorId: Long,
        operationKey: String,
    ): Map<Long, Int> = applyStockAdjustment(variantIds, adjustment, reason, operatorId, operationKey, allowMissingVariant = false)

    private fun applyStockAdjustment(
        variantIds: Collection<Long>,
        adjustment: Int,
        reason: String,
        operatorId: Long,
        operationKey: String,
        allowMissingVariant: Boolean,
    ): Map<Long, Int> {
        if (adjustment == 0 || adjustment !in -1_000_000..1_000_000) {
            throw ParamErrorException("库存调整量必须为 -1000000 至 1000000 之间的非零整数")
        }
        val normalizedReason = reason.trim()
        if (normalizedReason.isEmpty() || normalizedReason.length > 500) throw ParamErrorException("调账原因必须为 1 至 500 个字符")
        if (operatorId <= 0) throw ParamErrorException("调账操作人必须为有效管理员 ID")
        if (operationKey.isBlank() || operationKey.length > 128) {
            throw ParamErrorException("Idempotency-Key 必须为 1 至 128 个字符，不能只含空白")
        }
        val distinctIds = variantIds.distinct().sorted()
        if (distinctIds.isEmpty()) return emptyMap()
        if (distinctIds.size > 100) throw ParamErrorException("一次最多调整 100 个 SKU")
        adminAccessService.requireAdminForUpdate(operatorId)
        // The completed event and its audit rows commit together. The stable JSON prefix scopes lookup to this request key.
        val payloadPrefix = """{"operationKey":${stockOperationMapper.writeValueAsString(operationKey)},"""
        val committed = outboxRepository.findCommittedStockAdjustment(operatorId, payloadPrefix)
        if (committed != null) {
            val payload = stockOperationMapper.readTree(committed.payload)
            val adjustmentIds: List<Long> = stockOperationMapper.readValue(payload.required("adjustmentIds").toString())
            val recorded = stockAdjustmentRepository.findAllById(adjustmentIds).sortedBy { it.variantId }
            check(recorded.isNotEmpty() && recorded.size == adjustmentIds.size) { "库存调账幂等记录缺少对应流水" }
            if (recorded.map { it.variantId } != distinctIds || recorded.any { it.adjustment != adjustment || it.reason != normalizedReason }) {
                throw IdempotencyConflictException()
            }
            return recorded.associate { it.variantId to it.stockAfter }
        }
        val productIds = distinctIds.map {
            variantRepository.findProductIdById(it) ?: if (allowMissingVariant) {
                return emptyMap()
            } else {
                throw ParamErrorException("包含不存在的 SKU")
            }
        }.distinct().sorted()
        val products = productRepository.findAllByIdForUpdate(productIds)
        if (products.size != productIds.size) throw ParamErrorException("包含不存在的商品")
        if (products.any { it.deletedAt != null }) throw ParamErrorException("已删除商品不能调整库存")
        val variants = variantRepository.findAllByIdForUpdate(distinctIds)
        if (variants.size != distinctIds.size) {
            if (allowMissingVariant) return emptyMap()
            throw ParamErrorException("包含不存在的 SKU")
        }
        val reserved = if (adjustment > 0) {
            orderItemRepository.findPotentialRestockQuantities(distinctIds).associate { it.variantId to it.quantity }
        } else {
            emptyMap()
        }
        val adjustments = variants.map { variant ->
            val after = variant.warehouseVolume.toLong() + adjustment
            if (after !in 0L..Int.MAX_VALUE.toLong()) throw ParamErrorException("库存不足或已达到上限")
            if (adjustment > 0 && (reserved[variant.id] ?: 0L) > Int.MAX_VALUE.toLong() - after) {
                throw ParamErrorException("调整后库存与尚可回库的订单数量合计不能超过 ${Int.MAX_VALUE}")
            }
            ProductStockAdjustment(
                variantId = requireNotNull(variant.id),
                operatorId = operatorId,
                reason = normalizedReason,
                adjustment = adjustment,
                stockBefore = variant.warehouseVolume,
                stockAfter = after.toInt(),
            )
        }
        variants.zip(adjustments).forEach { (variant, entry) -> variant.warehouseVolume = entry.stockAfter }
        products.forEach(Product::markUpdated)
        variantRepository.saveAllAndFlush(variants)
        val saved = stockAdjustmentRepository.saveAllAndFlush(adjustments)
        val adjustmentIds = stockOperationMapper.writeValueAsString(saved.map { requireNotNull(it.id) })
        outboxRepository.save(
            OutboxEvent(
                aggregateType = "ADMIN_INVENTORY",
                aggregateId = operatorId,
                eventType = "STOCK_ADJUSTMENT_COMMITTED",
                payload = """${payloadPrefix}"adjustmentIds":$adjustmentIds}""",
                status = OutboxEvent.Status.ACKNOWLEDGED,
                acknowledgedAt = Instant.now(),
            ),
        )
        return adjustments.associate { it.variantId to it.stockAfter }
    }

    override fun listStockAdjustments(variantId: Long, page: Int, size: Int): Page<ProductStockAdjustment> {
        if (variantId <= 0 || page < 0 || size !in 1..100) throw ParamErrorException("SKU ID 必须大于 0，页码不能小于 0，每页数量为 1 至 100")
        return stockAdjustmentRepository.findAllByVariantIdOrderByCreatedAtDescIdDesc(variantId, PageRequest.of(page, size))
    }

    override fun listOrderStockMovements(variantId: Long, page: Int, size: Int): Page<OrderStockMovement> {
        if (variantId <= 0 || page < 0 || size !in 1..100) throw ParamErrorException("SKU ID 必须大于 0，页码不能小于 0，每页数量为 1 至 100")
        return outboxRepository.findAllByAggregateTypeAndAggregateIdAndEventTypeOrderByCreatedAtDescIdDesc(
            OrderStockMovement.AGGREGATE_TYPE,
            variantId,
            OrderStockMovement.EVENT_TYPE,
            PageRequest.of(page, size),
        ).map(OrderStockMovement::from)
    }
}
