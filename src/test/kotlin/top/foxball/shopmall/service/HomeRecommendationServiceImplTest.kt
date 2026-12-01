package top.foxball.shopmall.service

import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.domain.Specification
import top.foxball.shopmall.entity.jdbc.HomeRecommendationCategory
import top.foxball.shopmall.entity.jdbc.HomeRecommendationGroup
import top.foxball.shopmall.entity.jdbc.HomeRecommendationItem
import top.foxball.shopmall.entity.jdbc.HomeRecommendationPlan
import top.foxball.shopmall.entity.jdbc.HomeRecommendationSection
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductCategory
import top.foxball.shopmall.entity.jdbc.ProductImage
import top.foxball.shopmall.entity.jdbc.ProductType
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.Tag
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.repository.HomeRecommendationPlanRepository
import top.foxball.shopmall.repository.ProductCategoryRepository
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ProductTypeRepository
import top.foxball.shopmall.repository.TagRepository
import top.foxball.shopmall.service.impl.AdminHomeRecommendationServiceImpl
import top.foxball.shopmall.service.impl.HomeRecommendationServiceImpl
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HomeRecommendationServiceImplTest {
    private val planRepository = mock(HomeRecommendationPlanRepository::class.java)
    private val productRepository = mock(ProductRepository::class.java)
    private val productCategoryRepository = mock(ProductCategoryRepository::class.java)
    private val tagRepository = mock(TagRepository::class.java)
    private val currentInstant = Instant.parse("2026-08-12T04:00:00Z")
    private val currentTime = LocalDateTime.ofInstant(currentInstant, ZoneOffset.UTC)
    private val clock = mock(Clock::class.java)
    private val channel = HomeRecommendationPlan.Channel.CUSTOMER_WEB
    private val homeRecommendationCache = HomeRecommendationCache()
    private val service = HomeRecommendationServiceImpl(
        planRepository,
        productRepository,
        productCategoryRepository,
        homeRecommendationCache,
        clock,
        "UTC",
        60,
        top.foxball.shopmall.support.NoOpTransactionManager(),
        tagRepository,
    )

    @BeforeTest
    fun stubRecommendationBoundaryQueries() {
        `when`(clock.instant()).thenReturn(currentInstant)
        `when`(
            planRepository.findCurrentCandidates(
                HomeRecommendationPlan.Channel.CUSTOMER_WEB.name,
                java.time.LocalDateTime.of(2026, 8, 12, 4, 0),
            ),
        ).thenReturn(emptyList())
        `when`(
            planRepository.findAll(
                org.mockito.ArgumentMatchers.any<Specification<HomeRecommendationPlan>>(),
                org.mockito.ArgumentMatchers.any<Pageable>(),
            ),
        ).thenReturn(PageImpl(emptyList()))
    }

    @Test
    fun `manual selection strictly follows sort order even when a later item is pinned`() {
        val group = automaticGroup("manual").apply {
            selectionMode = HomeRecommendationGroup.SelectionMode.MANUAL
            replaceItems(
                listOf(
                    HomeRecommendationItem(productId = 1, pinned = false, sortOrder = 0),
                    HomeRecommendationItem(productId = 2, pinned = true, sortOrder = 1),
                ),
            )
        }
        `when`(productRepository.findRecommendationProductsByIdIn(listOf(1L, 2L)))
            .thenReturn(listOf(sellableProduct(1), sellableProduct(2)))

        val resolved = service.resolve(recommendationPlan(group))

        assertEquals(listOf(1L, 2L), resolved.sections.single().groups.single().products.map { it.product.id })
    }

    @Test
    fun `public recommendation only projects active tags from a manually selected product`() {
        val product = sellableProduct(31).apply {
            tags.add(Tag(id = 101, name = "current", active = true))
            tags.add(Tag(id = 102, name = "retired", active = false))
        }
        val group = automaticGroup("featured").apply {
            selectionMode = HomeRecommendationGroup.SelectionMode.MANUAL
            replaceItems(listOf(HomeRecommendationItem(productId = 31)))
        }
        val plan = recommendationPlan(group).apply { status = HomeRecommendationPlan.Status.PUBLISHED }
        `when`(planRepository.findCurrentCandidates(channel.name, currentTime)).thenReturn(listOf(plan))
        `when`(productRepository.findRecommendationProductsByIdIn(listOf(31L))).thenReturn(listOf(product))

        val recommendation = service.current().sections.single().groups.single().products.single()

        assertEquals(listOf("current"), recommendation.product.tags)
    }

    @Test
    fun `invalid stored tag filters never select unfiltered substitutes`() {
        val group = automaticGroup("featured").apply {
            tagId = 102
            fallbackStrategy = HomeRecommendationGroup.FallbackStrategy.LATEST
        }
        val plan = recommendationPlan(group).apply { fallbackEnabled = true }
        `when`(tagRepository.findAllById(setOf(102L))).thenReturn(
            listOf(Tag(id = 102, name = "retired", active = false)),
            emptyList(),
        )

        repeat(2) {
            val resolved = service.resolve(plan)

            assertEquals(plan.id, resolved.planId)
            assertFalse(resolved.fallback)
            assertTrue(resolved.sections.isEmpty())
        }
        verifyNoInteractions(productRepository)
    }

    @Test
    fun `hybrid groups preserve hand picked products when their automatic tag filter is inactive`() {
        val group = automaticGroup("featured").apply {
            selectionMode = HomeRecommendationGroup.SelectionMode.HYBRID
            tagId = 102
            fallbackStrategy = HomeRecommendationGroup.FallbackStrategy.LATEST
            replaceItems(listOf(HomeRecommendationItem(productId = 31, pinned = true)))
        }
        `when`(tagRepository.findAllById(setOf(102L))).thenReturn(listOf(Tag(id = 102, name = "retired", active = false)))
        `when`(productRepository.findRecommendationProductsByIdIn(listOf(31L))).thenReturn(listOf(sellableProduct(31)))

        val products = service.resolve(recommendationPlan(group)).sections.single().groups.single().products

        assertEquals(listOf(31L), products.map { it.product.id })
    }

    @Test
    fun `one hundred candidates fill six distinct sections of eight products`() {
        val products = (1L..100L).map { sellableProduct(it) }
        val plan = recommendationPlan(automaticGroup("unused")).apply {
            replaceSections(
                (0..5).map { index ->
                    recommendationSection("section_$index", automaticGroup("group_$index").apply { itemLimit = 8 }, index)
                },
            )
        }
        for (page in 0..3) {
            `when`(
                productRepository.findNewArrivalRecommendationCandidates(
                    Product.Status.ACTIVE, ProductVariant.Status.ACTIVE, 1, null, null, null,
                    java.time.LocalDateTime.of(2026, 7, 13, 4, 0), PageRequest.of(page, 32),
                ),
            ).thenReturn(products.drop(page * 32).take(32))
        }

        val resolved = service.resolve(plan)

        assertEquals(6, resolved.sections.size)
        assertEquals(List(6) { 8 }, resolved.sections.map { it.groups.single().products.size })
        assertEquals((1L..48L).toList(), resolved.sections.flatMap { it.groups.single().products.map { item -> item.product.id } })
    }

    @Test
    fun `configured homepage categories keep plan order and exclude inactive categories`() {
        val plan = recommendationPlan(automaticGroup("featured")).apply {
            replaceCategories(
                listOf(
                    HomeRecommendationCategory(categoryId = 2, imageUrl = "/images/two.jpg", altText = "Two", sortOrder = 0),
                    HomeRecommendationCategory(categoryId = 1, imageUrl = "/images/one.jpg", altText = "One", sortOrder = 1),
                ),
            )
        }
        `when`(productCategoryRepository.findAllById(listOf(2L, 1L))).thenReturn(
            listOf(
                ProductCategory(id = 1, code = "one", name = "One", status = ProductCategory.Status.INACTIVE),
                ProductCategory(id = 2, code = "two", name = "Two", status = ProductCategory.Status.ACTIVE),
            ),
        )

        val resolved = service.resolve(plan, useDefaultFallback = false)

        assertEquals(listOf(2L), resolved.categories.map { it.categoryId })
        assertEquals(listOf("/images/two.jpg"), resolved.categories.map { it.imageUrl })
    }

    @Test
    fun `missing published plan resolves the system default tabs`() {
        val products = (1L..4L).map { sellableProduct(it) }
        `when`(
            planRepository.findCurrentCandidates(
                HomeRecommendationPlan.Channel.CUSTOMER_WEB.name,
                java.time.LocalDateTime.of(2026, 8, 12, 4, 0),
            ),
        ).thenReturn(emptyList())
        `when`(
            productRepository.findNewArrivalRecommendationCandidates(
                Product.Status.ACTIVE,
                ProductVariant.Status.ACTIVE,
                1,
                null,
                null,
                null,
                java.time.LocalDateTime.of(2026, 7, 13, 4, 0),
                PageRequest.of(0, 32),
            ),
        ).thenReturn(products)
        `when`(
            productRepository.findBestSellerRecommendationCandidates(
                Product.Status.ACTIVE,
                ProductVariant.Status.ACTIVE,
                1,
                null,
                null,
                null,
                PageRequest.of(0, 32),
            ),
        ).thenReturn(products)

        val resolved = service.current(productLimitPerGroup = 4)

        assertTrue(resolved.fallback)
        assertEquals(null, resolved.planId)
        assertEquals(java.time.LocalDateTime.of(2026, 8, 12, 4, 0), resolved.generatedAt)
        assertEquals(HomeRecommendationSection.DisplayStyle.TABS, resolved.sections.single().displayStyle)
        assertEquals(listOf("new_arrivals", "best_sellers"), resolved.sections.single().groups.map { it.code })
        assertEquals(4, resolved.sections.single().groups.first().products.size)
    }

    @Test
    fun `current caches the immutable resolved response for the configured ttl`() {
        val product = sellableProduct(1)
        val plan = recommendationPlan(automaticGroup("featured")).apply {
            status = HomeRecommendationPlan.Status.PUBLISHED
            effectiveFrom = java.time.LocalDateTime.of(2026, 8, 11, 4, 0)
        }
        `when`(
            planRepository.findCurrentCandidates(
                HomeRecommendationPlan.Channel.CUSTOMER_WEB.name,
                java.time.LocalDateTime.of(2026, 8, 12, 4, 0),
            ),
        ).thenReturn(listOf(plan))
        `when`(
            productRepository.findNewArrivalRecommendationCandidates(
                Product.Status.ACTIVE,
                ProductVariant.Status.ACTIVE,
                1,
                null,
                null,
                null,
                java.time.LocalDateTime.of(2026, 7, 13, 4, 0),
                PageRequest.of(0, 32),
            ),
        ).thenReturn(listOf(product))

        val first = service.current()
        product.name = "Changed after resolution"
        val second = service.current()

        assertEquals(first.requestId, second.requestId)
        assertEquals("Product 1", second.sections.single().groups.single().products.single().product.name)
        verify(planRepository, times(1)).findCurrentCandidates(
            HomeRecommendationPlan.Channel.CUSTOMER_WEB.name,
            java.time.LocalDateTime.of(2026, 8, 12, 4, 0),
        )
        verify(productRepository, times(1)).findNewArrivalRecommendationCandidates(
            Product.Status.ACTIVE,
            ProductVariant.Status.ACTIVE,
            1,
            null,
            null,
            null,
            java.time.LocalDateTime.of(2026, 7, 13, 4, 0),
            PageRequest.of(0, 32),
        )
    }

    @Test
    fun `hybrid selection keeps pinned manual order skips invalid products and backfills automatically`() {
        val regular = sellableProduct(1)
        val pinned = sellableProduct(2)
        val automatic = sellableProduct(3)
        val invalid = sellableProduct(4, stock = 2)
        val group = HomeRecommendationGroup(
            code = "featured",
            selectionMode = HomeRecommendationGroup.SelectionMode.HYBRID,
            strategy = HomeRecommendationGroup.Strategy.NEW_ARRIVALS,
            itemLimit = 3,
            minimumStock = 5,
            lookbackDays = 30,
            fallbackStrategy = HomeRecommendationGroup.FallbackStrategy.NONE,
        ).apply {
            replaceItems(
                listOf(
                    HomeRecommendationItem(productId = 1, pinned = false, sortOrder = 0),
                    HomeRecommendationItem(productId = 2, pinned = true, customBadge = "STAFF PICK", sortOrder = 2),
                    HomeRecommendationItem(productId = 4, pinned = true, sortOrder = 3),
                ),
            )
        }
        val plan = recommendationPlan(group)
        `when`(productRepository.findRecommendationProductsByIdIn(listOf(1L, 2L, 4L)))
            .thenReturn(listOf(regular, pinned, invalid))
        `when`(
            productRepository.findNewArrivalRecommendationCandidates(
                Product.Status.ACTIVE,
                ProductVariant.Status.ACTIVE,
                5,
                null,
                null,
                null,
                java.time.LocalDateTime.of(2026, 7, 13, 4, 0),
                PageRequest.of(0, 32),
            ),
        ).thenReturn(listOf(automatic))

        val resolved = service.resolve(plan, productLimitPerGroup = 3)
        val resolvedGroup = resolved.sections.single().groups.single()

        assertEquals(5, resolvedGroup.minimumStock)
        assertEquals(listOf(2L, 1L, 3L), resolvedGroup.products.map { it.product.id })
        assertEquals("STAFF PICK", resolvedGroup.products.first().badge)
        assertEquals(listOf(1, 2, 3), resolvedGroup.products.map { it.context.position })
    }

    @Test
    fun `resolved product snapshot contains only sellable persistent variants`() {
        val product = sellableProduct(1)
        product.addVariant(
            ProductVariant(
                id = 11,
                sku = "SKU-INACTIVE",
                color = "Black",
                price = BigDecimal("29.99"),
                warehouseVolume = 10,
                status = ProductVariant.Status.INACTIVE,
                optionSignature = "inactive=true",
            ),
        )
        product.addVariant(
            ProductVariant(
                id = 12,
                sku = "SKU-LOW-STOCK",
                color = "Black",
                price = BigDecimal("29.99"),
                warehouseVolume = 0,
                status = ProductVariant.Status.ACTIVE,
                optionSignature = "stock=0",
            ),
        )
        product.addVariant(
            ProductVariant(
                id = 13,
                sku = "SKU-ZERO-PRICE",
                color = "Black",
                price = BigDecimal.ZERO,
                warehouseVolume = 10,
                status = ProductVariant.Status.ACTIVE,
                optionSignature = "price=0",
            ),
        )
        product.addVariant(
            ProductVariant(
                sku = "SKU-NOT-PERSISTED",
                color = "Black",
                price = BigDecimal("29.99"),
                warehouseVolume = 10,
                status = ProductVariant.Status.ACTIVE,
                optionSignature = "persistent=false",
            ),
        )
        `when`(
            productRepository.findNewArrivalRecommendationCandidates(
                Product.Status.ACTIVE,
                ProductVariant.Status.ACTIVE,
                1,
                null,
                null,
                null,
                java.time.LocalDateTime.of(2026, 7, 13, 4, 0),
                PageRequest.of(0, 32),
            ),
        ).thenReturn(listOf(product))

        val resolved = service.resolve(recommendationPlan(automaticGroup("featured")))
        val variants = resolved.sections.single().groups.single().products.single().product.variants

        assertEquals(listOf(10L), variants.map { it.id })
    }

    @Test
    fun `deduplication removes products already used by an earlier section`() {
        val products = listOf(sellableProduct(1), sellableProduct(2), sellableProduct(3))
        val firstGroup = automaticGroup("first")
        val secondGroup = automaticGroup("second")
        val firstSection = recommendationSection("first_section", firstGroup, sortOrder = 0)
        val secondSection = recommendationSection("second_section", secondGroup, sortOrder = 1)
        val plan = HomeRecommendationPlan(
            id = 8,
            name = "Deduplicated",
            fallbackEnabled = false,
            deduplicateAcrossSections = true,
        ).apply { replaceSections(listOf(firstSection, secondSection)) }
        `when`(
            productRepository.findNewArrivalRecommendationCandidates(
                Product.Status.ACTIVE,
                ProductVariant.Status.ACTIVE,
                1,
                null,
                null,
                null,
                java.time.LocalDateTime.of(2026, 7, 13, 4, 0),
                PageRequest.of(0, 32),
            ),
        ).thenReturn(products)

        val resolved = service.resolve(plan, productLimitPerGroup = 2)

        assertEquals(listOf(1L, 2L), resolved.sections[0].groups.single().products.map { it.product.id })
        assertEquals(listOf(3L), resolved.sections[1].groups.single().products.map { it.product.id })
    }

    @Test
    fun `publishing a hero with only an image-less sellable product is rejected before saving`() {
        val product = sellableProduct(1).apply { images.clear() }
        val group = automaticGroup("hero_products").apply {
            selectionMode = HomeRecommendationGroup.SelectionMode.MANUAL
            strategy = HomeRecommendationGroup.Strategy.EDITOR_PICKS
            replaceItems(listOf(HomeRecommendationItem(productId = 1)))
        }
        val draft = recommendationPlan(group).apply {
            effectiveFrom = currentTime.minusMinutes(1)
            fallbackEnabled = true
            sections.single().apply {
                code = HomeRecommendationSection.HERO_CAROUSEL_CODE
                displayStyle = HomeRecommendationSection.DisplayStyle.CAROUSEL
            }
        }
        val admin = AdminHomeRecommendationServiceImpl(
            planRepository,
            productRepository,
            productCategoryRepository,
            mock(ProductTypeRepository::class.java),
            mock(TagRepository::class.java),
            mock(AdminAccessService::class.java),
            service,
            homeRecommendationCache,
            clock,
            "UTC",
            mock(FileService::class.java),
        )
        `when`(planRepository.findByIdForUpdate(7)).thenReturn(draft)
        `when`(productRepository.findAllById(setOf(1L))).thenReturn(listOf(product))
        `when`(productRepository.findRecommendationProductsByIdIn(listOf(1L))).thenReturn(listOf(product))

        val error = assertFailsWith<ParamErrorException> { admin.publish(99, 7, 0) }

        assertEquals("首页顶部轮播解析后没有可展示商品", error.message)
        assertEquals(HomeRecommendationPlan.Status.DRAFT, draft.status)
        verify(planRepository, never()).saveAndFlush(draft)
    }

    @Test
    fun `a due schedule cannot replace the published plan until its hero has stock and a usable image`() {
        val published = recommendationPlan(automaticGroup("featured")).apply {
            status = HomeRecommendationPlan.Status.PUBLISHED
            effectiveFrom = currentTime.minusDays(1)
        }
        val scheduled = recommendationPlan(automaticGroup("hero_products")).apply {
            id = 8
            status = HomeRecommendationPlan.Status.SCHEDULED
            effectiveFrom = currentTime
            sections.single().apply {
                code = HomeRecommendationSection.HERO_CAROUSEL_CODE
                displayStyle = HomeRecommendationSection.DisplayStyle.CAROUSEL
                groups.single().apply {
                    selectionMode = HomeRecommendationGroup.SelectionMode.MANUAL
                    strategy = HomeRecommendationGroup.Strategy.EDITOR_PICKS
                    replaceItems(listOf(HomeRecommendationItem(productId = 2)))
                }
            }
        }
        val heroProduct = sellableProduct(2, stock = 0)
        `when`(planRepository.findCurrentCandidates(channel.name, currentTime))
            .thenReturn(listOf(scheduled, published))
        `when`(productRepository.findRecommendationProductsByIdIn(listOf(2L))).thenReturn(listOf(heroProduct))
        stubNewArrivalProducts(listOf(sellableProduct(1)))

        assertEquals(published.id, service.current().planId)

        heroProduct.variants.single().warehouseVolume = 10
        val image = heroProduct.images.single()
        heroProduct.images.clear()
        homeRecommendationCache.invalidateAll()
        assertEquals(published.id, service.current().planId)

        heroProduct.images.add(image)
        homeRecommendationCache.invalidateAll()
        val current = service.current(sectionLimit = 1, productLimitPerGroup = 1)
        assertEquals(scheduled.id, current.planId)
        assertEquals(2L, current.sections.single().groups.single().products.single().product.id)
        assertEquals(HomeRecommendationPlan.Status.SCHEDULED, scheduled.status)
    }

    @Test
    fun `a healthy lookup that crosses an expiration boundary reloads the newly due plan`() {
        val switchAt = currentTime.plusSeconds(1)
        val published = recommendationPlan(automaticGroup("published")).apply {
            status = HomeRecommendationPlan.Status.PUBLISHED
            effectiveFrom = currentTime.minusDays(1)
            effectiveUntil = switchAt
        }
        val scheduled = recommendationPlan(automaticGroup("scheduled")).apply {
            id = 8
            status = HomeRecommendationPlan.Status.SCHEDULED
            effectiveFrom = switchAt
        }
        var readTime = currentInstant
        `when`(clock.instant()).thenAnswer { readTime }
        `when`(planRepository.findCurrentCandidates(channel.name, currentTime)).thenAnswer {
            readTime = switchAt.toInstant(ZoneOffset.UTC)
            listOf(published)
        }
        `when`(planRepository.findCurrentCandidates(channel.name, switchAt)).thenReturn(listOf(scheduled))
        `when`(
            planRepository.findAll(
                org.mockito.ArgumentMatchers.any<Specification<HomeRecommendationPlan>>(),
                org.mockito.ArgumentMatchers.any<Pageable>(),
            ),
        ).thenReturn(PageImpl(listOf(scheduled)), PageImpl(emptyList()))
        `when`(
            productRepository.findNewArrivalRecommendationCandidates(
                Product.Status.ACTIVE, ProductVariant.Status.ACTIVE, 1, null, null, null,
                switchAt.minusDays(30), PageRequest.of(0, 32),
            ),
        ).thenReturn(listOf(sellableProduct(2)))

        val response = service.current()

        assertEquals(scheduled.id, response.planId)
        assertFalse(response.degraded)
        assertEquals(2L, response.sections.single().groups.single().products.single().product.id)
        assertEquals(response, service.current())
        verify(planRepository, times(1)).findCurrentCandidates(channel.name, switchAt)
    }

    @Test
    fun `retained empty sections still allow the plan to use system fallback`() {
        val plan = recommendationPlan(automaticGroup("featured").apply { minimumStock = 50 }).apply {
            fallbackEnabled = true
            sections.single().hideWhenEmpty = false
        }
        stubNewArrivalProducts(listOf(sellableProduct(1)))

        val result = service.resolve(plan)

        assertTrue(result.fallback)
        assertEquals(listOf(1L), result.sections.flatMap { it.groups }.flatMap { it.products }.map { it.product.id })
    }

    @Test
    fun `unbounded latest fallback leaves the new arrivals badge unset`() {
        val group = automaticGroup("featured").apply { fallbackStrategy = HomeRecommendationGroup.FallbackStrategy.LATEST }
        val oldProduct = sellableProduct(1).apply { createdAt = currentTime.minusDays(90) }
        `when`(
            productRepository.findLatestRecommendationCandidates(
                Product.Status.ACTIVE, ProductVariant.Status.ACTIVE, 1, null, null, null, PageRequest.of(0, 32),
            ),
        ).thenReturn(listOf(oldProduct))

        val product = service.resolve(recommendationPlan(group)).sections.single().groups.single().products.single()

        assertEquals(1L, product.product.id)
        assertNull(product.badge)
    }

    @Test
    fun `scheduled switch bounds stale snapshots even when the published plan itself remains effective`() {
        val switchAt = currentTime.plusSeconds(65)
        val published = recommendationPlan(automaticGroup("featured")).apply {
            status = HomeRecommendationPlan.Status.PUBLISHED
            effectiveFrom = currentTime.minusDays(1)
        }
        val future = HomeRecommendationPlan(id = 9, effectiveFrom = switchAt, status = HomeRecommendationPlan.Status.SCHEDULED)
        `when`(planRepository.findCurrentCandidates(channel.name, currentTime))
            .thenReturn(listOf(published))
        `when`(
            planRepository.findAll(
                org.mockito.ArgumentMatchers.any<Specification<HomeRecommendationPlan>>(),
                org.mockito.ArgumentMatchers.any<Pageable>(),
            ),
        ).thenReturn(PageImpl(listOf(future)))
        stubNewArrivalProducts(listOf(sellableProduct(1)))
        val healthy = service.current()

        val refreshAt = currentTime.plusSeconds(60)
        `when`(clock.instant()).thenReturn(refreshAt.toInstant(ZoneOffset.UTC))
        `when`(planRepository.findCurrentCandidates(channel.name, refreshAt))
            .thenThrow(DataAccessResourceFailureException("Test repository unavailable"))
        val stale = service.current()
        assertTrue(stale.degraded)
        assertEquals(published.id, stale.planId)
        assertEquals(healthy.generatedAt, stale.generatedAt)
        assertEquals(switchAt, stale.expiresAt)

        `when`(clock.instant()).thenReturn(switchAt.toInstant(ZoneOffset.UTC))
        `when`(planRepository.findCurrentCandidates(channel.name, switchAt))
            .thenThrow(DataAccessResourceFailureException("Test repository unavailable"))
        val degraded = service.current()
        assertTrue(degraded.degraded)
        assertNull(degraded.planId)
        assertTrue(degraded.sections.isEmpty())
        assertEquals(degraded, service.current())
        verify(planRepository, times(1)).findCurrentCandidates(channel.name, switchAt)
    }

    @Test
    fun `a published plan cannot be reused when its activity ends`() {
        val deadline = currentTime.plusSeconds(10)
        val published = recommendationPlan(automaticGroup("featured")).apply {
            status = HomeRecommendationPlan.Status.PUBLISHED
            effectiveFrom = currentTime.minusDays(1)
            effectiveUntil = deadline
        }
        `when`(planRepository.findCurrentCandidates(channel.name, currentTime))
            .thenReturn(listOf(published))
        stubNewArrivalProducts(listOf(sellableProduct(1)))
        assertEquals(deadline, service.current().expiresAt)

        `when`(clock.instant()).thenReturn(deadline.toInstant(ZoneOffset.UTC))
        `when`(planRepository.findCurrentCandidates(channel.name, deadline))
            .thenThrow(DataAccessResourceFailureException("Test repository unavailable"))
        val degraded = service.current()

        assertTrue(degraded.degraded)
        assertNull(degraded.planId)
    }

    private fun stubNewArrivalProducts(products: List<Product>) {
        `when`(
            productRepository.findNewArrivalRecommendationCandidates(
                Product.Status.ACTIVE, ProductVariant.Status.ACTIVE, 1, null, null, null,
                currentTime.minusDays(30), PageRequest.of(0, 32),
            ),
        ).thenReturn(products)
    }

    private fun recommendationPlan(group: HomeRecommendationGroup) = HomeRecommendationPlan(
        id = 7,
        name = "Homepage",
        fallbackEnabled = false,
        deduplicateAcrossSections = true,
    ).apply { replaceSections(listOf(recommendationSection("featured_section", group))) }

    private fun recommendationSection(
        code: String,
        group: HomeRecommendationGroup,
        sortOrder: Int = 0,
    ) = HomeRecommendationSection(
        code = code,
        title = code,
        displayStyle = HomeRecommendationSection.DisplayStyle.GRID,
        itemLimit = 8,
        sortOrder = sortOrder,
    ).apply { replaceGroups(listOf(group)) }

    private fun automaticGroup(code: String) = HomeRecommendationGroup(
        code = code,
        selectionMode = HomeRecommendationGroup.SelectionMode.AUTO,
        strategy = HomeRecommendationGroup.Strategy.NEW_ARRIVALS,
        itemLimit = 2,
        minimumStock = 1,
        lookbackDays = 30,
        fallbackStrategy = HomeRecommendationGroup.FallbackStrategy.NONE,
    )

    private fun sellableProduct(id: Long, stock: Int = 10) = Product(
        id = id,
        productType = ProductType(id = 1, code = "SWIMWEAR", name = "Swimwear"),
        name = "Product $id",
        status = Product.Status.ACTIVE,
        images = mutableListOf(ProductImage(url = "https://example.com/$id.jpg", primary = true)),
    ).apply {
        addVariant(
            ProductVariant(
                id = id * 10,
                sku = "SKU-$id",
                color = "Black",
                price = BigDecimal("29.99"),
                warehouseVolume = stock,
                salesVolume = id,
                status = ProductVariant.Status.ACTIVE,
                optionSignature = "color=black",
            ),
        )
    }
}
