package top.foxball.shopmall.service.impl

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.data.jpa.domain.Specification
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import top.foxball.shopmall.entity.jdbc.HomeRecommendationCategory
import top.foxball.shopmall.entity.jdbc.HomeRecommendationGroup
import top.foxball.shopmall.entity.jdbc.HomeRecommendationItem
import top.foxball.shopmall.entity.jdbc.HomeRecommendationPlan
import top.foxball.shopmall.entity.jdbc.HomeRecommendationSection
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductCategory
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.repository.HomeRecommendationPlanRepository
import top.foxball.shopmall.repository.ProductCategoryRepository
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.TagRepository
import top.foxball.shopmall.service.HomeRecommendationCache
import top.foxball.shopmall.service.HomeRecommendationService
import top.foxball.shopmall.service.publicationContentError
import java.time.Clock
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

@Service
class HomeRecommendationServiceImpl(
    private val planRepository: HomeRecommendationPlanRepository,
    private val productRepository: ProductRepository,
    private val productCategoryRepository: ProductCategoryRepository,
    private val homeRecommendationCache: HomeRecommendationCache,
    private val clock: Clock,
    @Value("\${shopmall.home-recommendation.time-zone:Asia/Shanghai}") recommendationTimeZone: String,
    @Value("\${shopmall.home-recommendation.cache-ttl-seconds:60}") private val cacheTtlSeconds: Long,
    transactionManager: PlatformTransactionManager,
    private val tagRepository: TagRepository,
) : HomeRecommendationService {
    private val recommendationZoneId = ZoneId.of(recommendationTimeZone)
    private val logger = LoggerFactory.getLogger(javaClass)
    private val readTransaction = TransactionTemplate(transactionManager).apply {
        isReadOnly = true
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
        isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
    }

    private data class SelectedProduct(
        val product: Product,
        val strategy: HomeRecommendationGroup.Strategy,
        val customBadge: String? = null,
        val showStrategyBadge: Boolean = true,
    )

    override fun current(sectionLimit: Int, productLimitPerGroup: Int?): HomeRecommendationService.ResolvedPlan {
        if (sectionLimit !in 1..20) throw ParamErrorException("section_limit 必须在 1 到 20 之间")
        if (productLimitPerGroup != null && productLimitPerGroup !in 1..24) {
            throw ParamErrorException("product_limit_per_group 必须在 1 到 24 之间")
        }
        return homeRecommendationCache.getOrLoadCurrent(
            HomeRecommendationPlan.Channel.CUSTOMER_WEB,
            sectionLimit,
            productLimitPerGroup,
            ::now,
        ) {
            val channel = HomeRecommendationPlan.Channel.CUSTOMER_WEB
            var boundary: LocalDateTime? = null
            var crossedBoundary: LocalDateTime? = null
            try {
                repeat(2) {
                    val currentTime = now()
                    val resolved = requireNotNull(readTransaction.execute {
                        val currentPlans = planRepository.findCurrentCandidates(channel.name, currentTime)
                        val published = currentPlans.firstOrNull { it.status == HomeRecommendationPlan.Status.PUBLISHED }
                        val scheduled = currentPlans.firstOrNull { it.status == HomeRecommendationPlan.Status.SCHEDULED }
                        boundary = listOfNotNull(published?.effectiveUntil, scheduled?.effectiveUntil).minOrNull()
                        val nextPlan = planRepository.findAll(
                            Specification<HomeRecommendationPlan> { root, _, cb ->
                                cb.and(
                                    cb.equal(root.get<HomeRecommendationPlan.Channel>("channel"), channel),
                                    root.get<HomeRecommendationPlan.Status>("status").`in`(
                                        HomeRecommendationPlan.Status.PUBLISHED, HomeRecommendationPlan.Status.SCHEDULED,
                                    ),
                                    cb.greaterThan(root.get("effectiveFrom"), currentTime),
                                )
                            },
                            PageRequest.of(0, 1, Sort.by("effectiveFrom").ascending()),
                        ).content.firstOrNull()
                        boundary = listOfNotNull(boundary, scheduled?.effectiveUntil, nextPlan?.effectiveFrom).minOrNull()
                        val newest = listOfNotNull(published, scheduled).maxWithOrNull(
                            compareBy<HomeRecommendationPlan> { it.effectiveFrom }.thenBy { it.publishedAt }.thenBy { it.id },
                        )
                        // 排期在调度前也可见，但必须先按完整配置复验商品，不受请求截断参数影响。
                        val approvedSchedule = if (scheduled != null && newest === scheduled) {
                            val full = resolvePlan(scheduled, 20, null, currentTime, fallback = false, useDefaultFallback = false)
                            full.takeIf { it.publicationContentError(scheduled) == null }
                        } else {
                            null
                        }
                        val plan = if (approvedSchedule != null) scheduled else published
                        boundary = listOfNotNull(plan?.effectiveUntil, nextPlan?.effectiveFrom).minOrNull()
                        val value = when {
                            plan == null -> resolveDefault(sectionLimit, productLimitPerGroup, currentTime)
                            approvedSchedule != null && sectionLimit >= plan.sections.size && productLimitPerGroup == null &&
                                (!plan.fallbackEnabled || approvedSchedule.sections.any { it.groups.isNotEmpty() }) -> approvedSchedule
                            else -> resolvePlan(plan, sectionLimit, productLimitPerGroup, currentTime, fallback = false)
                        }
                        value.copy(
                            expiresAt = minOf(value.expiresAt, boundary ?: value.expiresAt),
                            scheduleBoundary = boundary,
                        )
                    })
                    if (resolved.expiresAt > now()) return@getOrLoadCurrent resolved
                    // 下一次读取使用新的事务快照；故障时仍禁止复用跨过该切换点的旧缓存。
                    crossedBoundary = listOfNotNull(crossedBoundary, resolved.scheduleBoundary).minOrNull()
                }
                error("Recommendation expired while loading on both attempts")
            } catch (error: Exception) {
                val failedAt = now()
                val retryAt = failedAt.plusSeconds(cacheTtlSeconds.coerceIn(1, 5))
                homeRecommendationCache.getLastSuccessful(
                    channel,
                    sectionLimit,
                    productLimitPerGroup,
                )?.let { successfulSnapshot ->
                    val reuseUntil = minOf(
                        successfulSnapshot.expiresAt.plusSeconds(cacheTtlSeconds.coerceIn(1, 60)),
                        successfulSnapshot.scheduleBoundary ?: LocalDateTime.MAX,
                        crossedBoundary ?: LocalDateTime.MAX,
                        boundary ?: LocalDateTime.MAX,
                    )
                    if (failedAt < reuseUntil) {
                        logger.warn(
                            "Home recommendation load failed; serving the most recent successful snapshot " +
                                "(sectionLimit={}, productLimitPerGroup={})",
                            sectionLimit,
                            productLimitPerGroup,
                            error,
                        )
                        return@getOrLoadCurrent successfulSnapshot.copy(
                            degraded = true,
                            expiresAt = minOf(retryAt, reuseUntil),
                        )
                    }
                }
                val expiresAt = minOf(retryAt, boundary?.takeIf { it > failedAt } ?: retryAt)
                logger.warn(
                    "Home recommendation load failed; serving empty fallback until {} (sectionLimit={}, productLimitPerGroup={})",
                    expiresAt, sectionLimit, productLimitPerGroup, error,
                )
                HomeRecommendationService.ResolvedPlan(
                    planId = null,
                    planVersion = 0,
                    requestId = "rec_${UUID.randomUUID().toString().replace("-", "")}",
                    generatedAt = failedAt,
                    expiresAt = expiresAt,
                    sections = emptyList(),
                    fallback = true,
                    degraded = true,
                )
            }
        }
    }

    @Transactional(readOnly = true)
    override fun resolve(
        plan: HomeRecommendationPlan,
        sectionLimit: Int,
        productLimitPerGroup: Int?,
        useDefaultFallback: Boolean,
    ): HomeRecommendationService.ResolvedPlan {
        if (sectionLimit !in 1..20) throw ParamErrorException("section_limit 必须在 1 到 20 之间")
        if (productLimitPerGroup != null && productLimitPerGroup !in 1..24) {
            throw ParamErrorException("product_limit_per_group 必须在 1 到 24 之间")
        }
        return resolvePlan(
            plan,
            sectionLimit,
            productLimitPerGroup,
            now(),
            fallback = false,
            useDefaultFallback = useDefaultFallback,
        )
    }

    private fun resolvePlan(
        plan: HomeRecommendationPlan,
        sectionLimit: Int,
        productLimitPerGroup: Int?,
        currentTime: LocalDateTime,
        fallback: Boolean,
        useDefaultFallback: Boolean = true,
    ): HomeRecommendationService.ResolvedPlan {
        initializePlan(plan)
        val requestId = "rec_${UUID.randomUUID().toString().replace("-", "")}"
        val manualIds = plan.sections.flatMap { section -> section.groups.flatMap { group -> group.items.map { it.productId } } }.distinct()
        val manualProducts = if (manualIds.isEmpty()) emptyMap() else {
            productRepository.findRecommendationProductsByIdIn(manualIds)
                .onEach(::initializeProduct)
                .associateBy { requireNotNull(it.id) }
        }
        val globallySeen = linkedSetOf<Long>()
        val configuredCategoryIds = plan.categories.map { it.categoryId }.distinct()
        val configuredCategories = if (configuredCategoryIds.isEmpty()) emptyMap() else {
            productCategoryRepository.findAllById(configuredCategoryIds)
                .filter { it.status == ProductCategory.Status.ACTIVE && it.parent == null }
                .associateBy { requireNotNull(it.id) }
        }
        val categories = plan.categories.sortedWith(
            compareBy(HomeRecommendationCategory::sortOrder).thenBy(HomeRecommendationCategory::id),
        ).mapNotNull { recommendationCategory ->
            val category = configuredCategories[recommendationCategory.categoryId] ?: return@mapNotNull null
            HomeRecommendationService.ResolvedCategory(
                id = recommendationCategory.id,
                categoryId = recommendationCategory.categoryId,
                code = category.code,
                name = category.name,
                imageUrl = recommendationCategory.imageUrl,
                altText = recommendationCategory.altText,
            )
        }
        val sections = mutableListOf<HomeRecommendationService.ResolvedSection>()
        val configuredSections = plan.sections.sortedWith(compareBy(HomeRecommendationSection::sortOrder, HomeRecommendationSection::id))
            .take(sectionLimit)
        val tagFilters = configuredSections.flatMap { it.groups }
            .filter {
                it.selectionMode != HomeRecommendationGroup.SelectionMode.MANUAL ||
                    it.fallbackStrategy != HomeRecommendationGroup.FallbackStrategy.NONE
            }
            .mapNotNull { it.tagId }
            .toSet()
        val inactiveTagFilters = if (tagFilters.isEmpty()) emptySet() else {
            tagFilters - tagRepository.findAllById(tagFilters).filter { it.active }.mapNotNull { it.id }.toSet()
        }
        configuredSections
            .forEach { section ->
                val seenBeforeSection = globallySeen.toSet()
                val seenInSection = linkedSetOf<Long>()
                val groups = section.groups.sortedWith(compareBy(HomeRecommendationGroup::sortOrder, HomeRecommendationGroup::id))
                    .mapNotNull { group ->
                        val configuredLimit = minOf(group.itemLimit, section.itemLimit, productLimitPerGroup ?: 24)
                        val resolved = resolveGroup(
                            planId = plan.id,
                            requestId = requestId,
                            section = section,
                            group = group,
                            limit = configuredLimit,
                            excludedIds = if (plan.deduplicateAcrossSections) seenBeforeSection else emptySet(),
                            manualProducts = manualProducts,
                            currentTime = currentTime,
                            allowAutomaticSelection = group.tagId !in inactiveTagFilters,
                        )
                        seenInSection += resolved.products.map { it.product.id }
                        resolved.takeIf { it.products.isNotEmpty() }
                    }
                globallySeen += seenInSection
                if (groups.isNotEmpty() || !section.hideWhenEmpty) {
                    sections += HomeRecommendationService.ResolvedSection(
                        id = section.id,
                        code = section.code,
                        eyebrow = section.eyebrow,
                        title = section.title,
                        subtitle = section.subtitle,
                        displayStyle = section.displayStyle,
                        desktopColumns = section.desktopColumns,
                        mobileColumns = section.mobileColumns,
                        linkLabel = section.linkLabel,
                        linkUrl = section.linkUrl,
                        groups = groups,
                    )
                }
        }
        if (sections.none { it.groups.isNotEmpty() } && plan.fallbackEnabled && !fallback && useDefaultFallback &&
            inactiveTagFilters.isEmpty()
        ) {
            val default = resolveDefault(sectionLimit, productLimitPerGroup, currentTime)
            return default.copy(
                expiresAt = minOf(default.expiresAt, plan.effectiveUntil ?: default.expiresAt),
                categoriesConfigured = plan.categories.isNotEmpty(),
                categories = categories,
            )
        }
        return HomeRecommendationService.ResolvedPlan(
            planId = plan.id,
            planVersion = plan.version,
            requestId = requestId,
            generatedAt = currentTime,
            expiresAt = minOf(
                currentTime.plusSeconds(cacheTtlSeconds.coerceAtLeast(1)),
                plan.effectiveUntil ?: LocalDateTime.MAX,
            ),
            categoriesConfigured = plan.categories.isNotEmpty(),
            categories = categories,
            sections = sections,
            fallback = fallback,
        )
    }

    private fun resolveDefault(
        sectionLimit: Int,
        productLimitPerGroup: Int?,
        currentTime: LocalDateTime,
    ): HomeRecommendationService.ResolvedPlan {
        val plan = HomeRecommendationPlan(
            name = "System default homepage recommendations",
            status = HomeRecommendationPlan.Status.PUBLISHED,
            effectiveFrom = currentTime,
            fallbackEnabled = false,
            deduplicateAcrossSections = true,
        )
        val section = HomeRecommendationSection(
            code = "whats_hot",
            eyebrow = "TRENDING NOW",
            title = "What's hot right now",
            subtitle = "Discover the latest arrivals and customer favorites.",
            displayStyle = HomeRecommendationSection.DisplayStyle.TABS,
            desktopColumns = 4,
            mobileColumns = 2,
            linkLabel = "Shop all",
            linkUrl = "/collections/shop",
            itemLimit = 8,
            hideWhenEmpty = true,
        )
        section.replaceGroups(
            listOf(
                HomeRecommendationGroup(
                    code = "new_arrivals",
                    title = "New Arrivals",
                    selectionMode = HomeRecommendationGroup.SelectionMode.AUTO,
                    strategy = HomeRecommendationGroup.Strategy.NEW_ARRIVALS,
                    itemLimit = 8,
                    lookbackDays = 30,
                    minimumStock = 1,
                    fallbackStrategy = HomeRecommendationGroup.FallbackStrategy.LATEST,
                    sortOrder = 0,
                ),
                HomeRecommendationGroup(
                    code = "best_sellers",
                    title = "Best Sellers",
                    selectionMode = HomeRecommendationGroup.SelectionMode.AUTO,
                    strategy = HomeRecommendationGroup.Strategy.BEST_SELLERS,
                    itemLimit = 8,
                    lookbackDays = null,
                    minimumStock = 1,
                    fallbackStrategy = HomeRecommendationGroup.FallbackStrategy.LATEST,
                    sortOrder = 1,
                ),
            ),
        )
        plan.replaceSections(listOf(section))
        return resolvePlan(plan, sectionLimit, productLimitPerGroup, currentTime, fallback = true)
    }

    private fun resolveGroup(
        planId: Long?,
        requestId: String,
        section: HomeRecommendationSection,
        group: HomeRecommendationGroup,
        limit: Int,
        excludedIds: Set<Long>,
        manualProducts: Map<Long, Product>,
        currentTime: LocalDateTime,
        allowAutomaticSelection: Boolean,
    ): HomeRecommendationService.ResolvedGroup {
        val selected = linkedMapOf<Long, SelectedProduct>()
        val requireImage = section.code == HomeRecommendationSection.HERO_CAROUSEL_CODE
        if (group.selectionMode != HomeRecommendationGroup.SelectionMode.AUTO) {
            val manualOrder = compareBy<HomeRecommendationItem> { it.sortOrder }.thenBy { it.id }
            val order = if (group.selectionMode == HomeRecommendationGroup.SelectionMode.HYBRID) {
                compareByDescending<HomeRecommendationItem> { it.pinned }.then(manualOrder)
            } else {
                manualOrder
            }
            for (item in group.items.sortedWith(order)) {
                if (selected.size >= limit) break
                val product = manualProducts[item.productId]
                if (
                    product != null && item.productId !in excludedIds && item.productId !in selected &&
                    eligible(product, group.minimumStock, requireImage = requireImage)
                ) {
                    selected[item.productId] = SelectedProduct(product, group.strategy, item.customBadge)
                }
            }
        }
        if (allowAutomaticSelection && group.selectionMode != HomeRecommendationGroup.SelectionMode.MANUAL && selected.size < limit) {
            appendCandidates(group.strategy, group, currentTime, limit, excludedIds, selected)
        }
        if (allowAutomaticSelection && selected.size < limit) {
            val fallbackStrategy = when (group.fallbackStrategy) {
                HomeRecommendationGroup.FallbackStrategy.NONE -> null
                HomeRecommendationGroup.FallbackStrategy.LATEST -> HomeRecommendationGroup.Strategy.NEW_ARRIVALS
                HomeRecommendationGroup.FallbackStrategy.BEST_SELLERS -> HomeRecommendationGroup.Strategy.BEST_SELLERS
            }
            if (fallbackStrategy != null) {
                val fallbackGroup = HomeRecommendationGroup(
                    strategy = fallbackStrategy,
                    minimumStock = group.minimumStock,
                    categoryId = group.categoryId,
                    productType = group.productType,
                    tagId = group.tagId,
                    lookbackDays = null,
                )
                appendCandidates(
                    fallbackStrategy,
                    fallbackGroup,
                    currentTime,
                    limit,
                    excludedIds,
                    selected,
                    showStrategyBadge = group.fallbackStrategy != HomeRecommendationGroup.FallbackStrategy.LATEST,
                )
            }
        }
        val products = selected.values.take(limit).mapIndexed { index, (product, strategy, customBadge, showStrategyBadge) ->
            HomeRecommendationService.ResolvedProduct(
                product = HomeRecommendationService.ProductData(
                    id = requireNotNull(product.id),
                    productType = requireNotNull(product.productType).code,
                    categoryId = product.category?.id,
                    name = product.name,
                    status = product.status,
                    highlights = product.highlights.toList(),
                    materials = product.materials.map {
                        HomeRecommendationService.ProductMaterialData(it.name, it.percentage)
                    },
                    images = product.images.mapIndexed { imageIndex, image ->
                        HomeRecommendationService.ProductImageData(
                            url = image.url,
                            altText = image.altText,
                            primary = image.primary,
                            sortOrder = imageIndex,
                        )
                    },
                    videoUrl = product.videoUrl,
                    attributes = product.attributes.map {
                        HomeRecommendationService.ProductAttributeData(it.code, it.value)
                    },
                    fitSense = product.fitSense,
                    description = product.description,
                    designAndExtras = product.designAndExtras.toList(),
                    careInstructions = product.careInstructions.map { it.text },
                    tags = product.tags.filter { it.active }.map { it.name }.sorted(),
                    score = product.score,
                    variants = product.variants
                        .filter { variant ->
                            variant.id != null && variant.status == ProductVariant.Status.ACTIVE &&
                                variant.warehouseVolume >= group.minimumStock && variant.price.signum() > 0
                        }
                        .sortedWith(compareBy(ProductVariant::displayOrder, ProductVariant::id))
                        .map { variant ->
                            HomeRecommendationService.ProductVariantData(
                                id = requireNotNull(variant.id),
                                sku = variant.sku,
                                size = variant.size,
                                color = variant.color,
                                price = variant.price,
                                warehouseVolume = variant.warehouseVolume,
                                salesVolume = variant.salesVolume,
                                displayOrder = variant.displayOrder,
                                status = variant.status,
                                attributes = variant.attributes.map {
                                    HomeRecommendationService.ProductAttributeData(it.code, it.value)
                                },
                            )
                        },
                    createdAt = product.createdAt,
                    updatedAt = product.updatedAt,
                ),
                badge = customBadge ?: if (showStrategyBadge) {
                    when (strategy) {
                        HomeRecommendationGroup.Strategy.NEW_ARRIVALS -> "NEW"
                        HomeRecommendationGroup.Strategy.BEST_SELLERS -> "BEST SELLER"
                        HomeRecommendationGroup.Strategy.HIGH_RATED -> "TOP RATED"
                        HomeRecommendationGroup.Strategy.EDITOR_PICKS -> null
                    }
                } else {
                    null
                },
                context = HomeRecommendationService.RecommendationContext(
                    requestId = requestId,
                    planId = planId,
                    sectionCode = section.code,
                    groupCode = group.code,
                    strategy = strategy,
                    position = index + 1,
                ),
            )
        }
        return HomeRecommendationService.ResolvedGroup(
            id = group.id,
            code = group.code,
            title = group.title,
            selectionMode = group.selectionMode,
            strategy = group.strategy,
            minimumStock = group.minimumStock,
            products = products,
        )
    }

    private fun appendCandidates(
        strategy: HomeRecommendationGroup.Strategy,
        group: HomeRecommendationGroup,
        currentTime: LocalDateTime,
        limit: Int,
        excludedIds: Set<Long>,
        selected: MutableMap<Long, SelectedProduct>,
        showStrategyBadge: Boolean = true,
    ) {
        val pageSize = maxOf(limit * 4, 32).coerceAtMost(100)
        // 每个策略最多 16 页、每页最多 100 条；达到目标或候选耗尽即停止。
        for (page in 0 until 16) {
            val candidates = candidateProducts(strategy, group, currentTime, PageRequest.of(page, pageSize))
            for (product in candidates) {
                val productId = product.id ?: continue
                if (productId !in excludedIds && productId !in selected && eligible(product, group.minimumStock)) {
                    selected[productId] = SelectedProduct(product, strategy, showStrategyBadge = showStrategyBadge)
                    if (selected.size >= limit) return
                }
            }
            if (candidates.size < pageSize) return
        }
        logger.warn("Home recommendation candidate scan capped at 16 pages: strategy={}, group={}, selected={}, limit={}",
            strategy, group.code, selected.size, limit)
    }

    private fun candidateProducts(
        strategy: HomeRecommendationGroup.Strategy,
        group: HomeRecommendationGroup,
        currentTime: LocalDateTime,
        pageable: PageRequest,
    ): List<Product> {
        val productType = group.productType?.trim()?.uppercase()?.takeIf(String::isNotEmpty)
        val products = when (strategy) {
            HomeRecommendationGroup.Strategy.NEW_ARRIVALS -> {
                if (group.lookbackDays == null) {
                    productRepository.findLatestRecommendationCandidates(
                        Product.Status.ACTIVE,
                        ProductVariant.Status.ACTIVE,
                        group.minimumStock,
                        group.categoryId,
                        productType,
                        group.tagId,
                        pageable,
                    )
                } else {
                    productRepository.findNewArrivalRecommendationCandidates(
                        Product.Status.ACTIVE,
                        ProductVariant.Status.ACTIVE,
                        group.minimumStock,
                        group.categoryId,
                        productType,
                        group.tagId,
                        currentTime.minusDays(group.lookbackDays!!.toLong()),
                        pageable,
                    )
                }
            }
            HomeRecommendationGroup.Strategy.BEST_SELLERS -> productRepository.findBestSellerRecommendationCandidates(
                Product.Status.ACTIVE,
                ProductVariant.Status.ACTIVE,
                group.minimumStock,
                group.categoryId,
                productType,
                group.tagId,
                pageable,
            )
            HomeRecommendationGroup.Strategy.HIGH_RATED -> productRepository.findHighRatedRecommendationCandidates(
                Product.Status.ACTIVE,
                ProductVariant.Status.ACTIVE,
                group.minimumStock,
                group.categoryId,
                productType,
                group.tagId,
                pageable,
            )
            HomeRecommendationGroup.Strategy.EDITOR_PICKS -> emptyList()
        }
        products.forEach(::initializeProduct)
        return products
    }

    private fun eligible(product: Product, minimumStock: Int, requireImage: Boolean = true): Boolean =
        product.id != null && product.productType != null && product.status == Product.Status.ACTIVE &&
            product.deletedAt == null && (!requireImage || product.images.any { it.url.isNotBlank() }) && product.variants.any {
                it.id != null && it.status == ProductVariant.Status.ACTIVE &&
                    it.warehouseVolume >= minimumStock && it.price.signum() > 0
            }

    private fun initializePlan(plan: HomeRecommendationPlan) {
        plan.categories.size
        plan.sections.forEach { section ->
            section.groups.forEach { group -> group.items.size }
        }
    }

    private fun initializeProduct(product: Product) {
        product.productType?.code
        product.category?.id
        product.images.size
        product.tags.size
        product.attributes.size
        product.variants.forEach { it.attributes.size }
    }

    private fun now(): LocalDateTime = LocalDateTime.ofInstant(clock.instant(), recommendationZoneId)
}
