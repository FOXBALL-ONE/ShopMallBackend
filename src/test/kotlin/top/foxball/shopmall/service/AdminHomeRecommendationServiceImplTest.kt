package top.foxball.shopmall.service

import org.mockito.Mockito.doThrow
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import top.foxball.shopmall.entity.jdbc.HomeRecommendationCategory
import top.foxball.shopmall.entity.jdbc.HomeRecommendationGroup
import top.foxball.shopmall.entity.jdbc.HomeRecommendationItem
import top.foxball.shopmall.entity.jdbc.HomeRecommendationPlan
import top.foxball.shopmall.entity.jdbc.HomeRecommendationSection
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductCategory
import top.foxball.shopmall.entity.jdbc.Tag
import top.foxball.shopmall.handler.HomeRecommendationScheduleConflictException
import top.foxball.shopmall.handler.HomeRecommendationVersionConflictException
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.repository.HomeRecommendationPlanRepository
import top.foxball.shopmall.repository.ProductCategoryRepository
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ProductTypeRepository
import top.foxball.shopmall.repository.TagRepository
import top.foxball.shopmall.service.impl.AdminHomeRecommendationServiceImpl
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdminHomeRecommendationServiceImplTest {
    private val planRepository = mock(HomeRecommendationPlanRepository::class.java)
    private val productRepository = mock(ProductRepository::class.java)
    private val productCategoryRepository = mock(ProductCategoryRepository::class.java)
    private val productTypeRepository = mock(ProductTypeRepository::class.java)
    private val tagRepository = mock(TagRepository::class.java)
    private val adminAccessService = mock(AdminAccessService::class.java)
    private val homeRecommendationService = mock(HomeRecommendationService::class.java)
    private val homeRecommendationCache = HomeRecommendationCache()
    private val fileService = mock(FileService::class.java)
    private val currentTime = LocalDateTime.of(2026, 8, 12, 12, 0)
    private val service = AdminHomeRecommendationServiceImpl(
        planRepository,
        productRepository,
        productCategoryRepository,
        productTypeRepository,
        tagRepository,
        adminAccessService,
        homeRecommendationService,
        homeRecommendationCache,
        Clock.fixed(Instant.parse("2026-08-12T12:00:00Z"), ZoneOffset.UTC),
        "UTC",
        fileService,
    )

    @Test
    fun `new bindings require an active tag and unchanged historical bindings can be edited or removed`() {
        val retired = Tag(id = 102, name = "Retired", active = false)
        `when`(tagRepository.findAllByIdForUpdate(setOf(102L))).thenReturn(listOf(retired))
        `when`(planRepository.saveAndFlush(org.mockito.ArgumentMatchers.any(HomeRecommendationPlan::class.java)))
            .thenAnswer { it.arguments[0] as HomeRecommendationPlan }
        val binding = groupCommand().copy(tagId = 102)
        val sections = listOf(sectionCommand(groups = listOf(binding)))
        assertContains(
            assertFailsWith<ParamErrorException> { service.create(99, createCommand(sections)) }.message.orEmpty(),
            "已停用或不存在",
        )

        val plan = plan(id = 7).apply { this.sections.single().groups.single().tagId = 102 }
        `when`(planRepository.findByIdForUpdate(7)).thenReturn(plan)
        val editing = updateCommand(0).copy(name = "Renamed", sections = sections)
        val retained = assertNotNull(service.update(99, 7, editing))
        assertEquals("Renamed", retained.name)
        assertEquals(102L, retained.sections.single().groups.single().tagId)
        val movedBinding = sectionCommand(groups = listOf(binding.copy(code = "different")))
        assertFailsWith<ParamErrorException> { service.update(99, 7, editing.copy(sections = listOf(movedBinding))) }
        assertContains(
            assertFailsWith<ParamErrorException> { service.copy(99, 7, 0) }.message.orEmpty(),
            "已停用或不存在",
        )
        assertFailsWith<ParamErrorException> { service.publish(99, 7, 0) }
        val cleared = assertNotNull(service.update(99, 7, updateCommand(0)))
        assertNull(cleared.sections.single().groups.single().tagId)

        retired.active = true
        val created = service.create(99, createCommand(sections))
        assertEquals(102L, created.sections.single().groups.single().tagId)
    }

    @Test
    fun `create stores ordered homepage categories with normalized image metadata`() {
        val imageUrl = "http://localhost:8080/api/product-images/03270a20-2072-49e3-aa66-85fdb68dc50a?signature=test"
        val category = ProductCategory(id = 2, code = "swimwear", name = "Swimwear")
        `when`(productCategoryRepository.findAllById(setOf(2L))).thenReturn(listOf(category))
        `when`(planRepository.saveAndFlush(org.mockito.ArgumentMatchers.any(HomeRecommendationPlan::class.java)))
            .thenAnswer { invocation -> invocation.arguments[0] as HomeRecommendationPlan }

        val created = service.create(
            99,
            createCommand(
                categories = listOf(
                    AdminHomeRecommendationService.CategoryCommand(
                        categoryId = 2,
                        imageUrl = " $imageUrl ",
                        altText = " Swimwear collection ",
                        sortOrder = 0,
                    ),
                ),
                sections = listOf(sectionCommand()),
            ),
        )

        assertEquals(listOf(2L), created.categories.map { it.categoryId })
        assertEquals(imageUrl, created.categories.single().imageUrl)
        assertEquals("Swimwear collection", created.categories.single().altText)
        val writes = inOrder(fileService, planRepository)
        writes.verify(fileService).lockManagedImageReferences(listOf(imageUrl))
        writes.verify(planRepository).saveAndFlush(created)
    }

    @Test
    fun `update locks new or changed image URLs once before replacing category rows`() {
        val unchanged = "/api/product-images/82d7fea3-c7df-46fd-9ef2-e2c8ceccc3e9"
        val replacement = "/api/product-images/03270a20-2072-49e3-aa66-85fdb68dc50a"
        val external = "https://example.com/category.jpg"
        val plan = plan(id = 7).apply {
            replaceCategories(
                listOf(
                    HomeRecommendationCategory(categoryId = 2, imageUrl = unchanged),
                    HomeRecommendationCategory(categoryId = 3, imageUrl = "/images/previous.jpg", sortOrder = 1),
                ),
            )
        }
        `when`(planRepository.findByIdForUpdate(7)).thenReturn(plan)
        `when`(planRepository.saveAndFlush(plan)).thenReturn(plan)
        `when`(productCategoryRepository.findAllById(setOf(2L, 3L, 4L)))
            .thenReturn((2L..4L).map { ProductCategory(id = it, code = "category-$it", name = "Category $it") })

        val command = updateCommand(0).copy(
            categories = listOf(
                AdminHomeRecommendationService.CategoryCommand(2, unchanged, "New alt text", 0),
                AdminHomeRecommendationService.CategoryCommand(3, replacement, null, 1),
                AdminHomeRecommendationService.CategoryCommand(4, external, null, 2),
            ),
        )
        val updated = assertNotNull(service.update(99, 7, command))

        assertEquals(listOf(unchanged, replacement, external), updated.categories.map { it.imageUrl })
        val writes = inOrder(fileService, planRepository)
        writes.verify(fileService, times(1)).lockManagedImageReferences(listOf(replacement, external))
        writes.verify(planRepository).flush()
        writes.verify(planRepository).saveAndFlush(updated)
        verify(fileService, never()).lockManagedImageReferences(listOf(unchanged))
    }

    @Test
    fun `invalid managed image rejects updates and copied references before persistence`() {
        val invalidImage = "/api/product-images/03270a20-2072-49e3-aa66-85fdb68dc50a"
        val existingImage = "/images/feature.jpg"
        val original = plan(id = 7).apply {
            replaceCategories(listOf(HomeRecommendationCategory(categoryId = 2, imageUrl = existingImage)))
        }
        val source = plan(id = 8).apply {
            replaceCategories(listOf(HomeRecommendationCategory(categoryId = 2, imageUrl = invalidImage)))
        }
        `when`(planRepository.findByIdForUpdate(7)).thenReturn(original)
        `when`(planRepository.findByIdForUpdate(8)).thenReturn(source)
        `when`(productCategoryRepository.findAllById(setOf(2L)))
            .thenReturn(listOf(ProductCategory(id = 2, code = "featured", name = "Featured")))
        doThrow(ParamErrorException("受管图片不存在")).`when`(fileService).lockManagedImageReferences(listOf(invalidImage))

        val command = updateCommand(0).copy(
            categories = listOf(AdminHomeRecommendationService.CategoryCommand(2, invalidImage, null, 0)),
        )
        assertFailsWith<ParamErrorException> { service.update(99, 7, command) }
        assertFailsWith<ParamErrorException> { service.copy(99, 8, 0) }

        assertEquals(existingImage, original.categories.single().imageUrl)
        assertEquals(invalidImage, source.categories.single().imageUrl)
        verify(fileService, times(2)).lockManagedImageReferences(listOf(invalidImage))
        verify(planRepository, never()).flush()
        verify(planRepository, never()).saveAndFlush(org.mockito.ArgumentMatchers.any(HomeRecommendationPlan::class.java))
    }

    @Test
    fun `homepage categories reject inactive or nested catalog categories`() {
        val inactive = ProductCategory(
            id = 2,
            code = "inactive",
            name = "Inactive",
            status = ProductCategory.Status.INACTIVE,
        )
        `when`(productCategoryRepository.findAllById(setOf(2L))).thenReturn(listOf(inactive))

        val error = assertFailsWith<ParamErrorException> {
            service.create(
                99,
                createCommand(
                    categories = listOf(
                        AdminHomeRecommendationService.CategoryCommand(2, "/images/inactive.jpg", null, 0),
                    ),
                    sections = listOf(sectionCommand()),
                ),
            )
        }

        assertEquals("首页展示分类必须是启用中的顶级分类：Inactive", error.message)
    }

    @Test
    fun `stale update version reports the current version before validation`() {
        val plan = plan(id = 7, version = 4)
        `when`(planRepository.findByIdForUpdate(7)).thenReturn(plan)

        val error = assertFailsWith<HomeRecommendationVersionConflictException> {
            service.update(99, 7, updateCommand(expectedVersion = 3))
        }

        assertEquals(4, error.actualVersion)
        verify(planRepository, never()).saveAndFlush(plan)
    }

    @Test
    fun `tabs section requires at least two configured groups`() {
        val command = createCommand(
            sections = listOf(sectionCommand(displayStyle = HomeRecommendationSection.DisplayStyle.TABS)),
        )

        val error = assertFailsWith<ParamErrorException> { service.create(99, command) }

        assertEquals("第 1 个楼层 使用 TABS 时至少需要两个商品组", error.message)
        verify(planRepository, never()).saveAndFlush(org.mockito.ArgumentMatchers.any(HomeRecommendationPlan::class.java))
    }

    @Test
    fun `manual selection rejects missing referenced products`() {
        val manualGroup = groupCommand(
            selectionMode = HomeRecommendationGroup.SelectionMode.MANUAL,
            strategy = HomeRecommendationGroup.Strategy.EDITOR_PICKS,
            items = listOf(AdminHomeRecommendationService.ItemCommand(88, false, null, 0)),
        )
        `when`(productRepository.findAllById(setOf(88L))).thenReturn(emptyList())

        val error = assertFailsWith<ParamErrorException> {
            service.create(99, createCommand(sections = listOf(sectionCommand(groups = listOf(manualGroup)))))
        }

        assertEquals("商品不存在：88", error.message)
        verify(planRepository, never()).saveAndFlush(org.mockito.ArgumentMatchers.any(HomeRecommendationPlan::class.java))
    }

    @Test
    fun `hero carousel requires carousel display style`() {
        val error = assertFailsWith<ParamErrorException> {
            service.create(
                99,
                createCommand(
                    sections = listOf(
                        sectionCommand(
                            code = HomeRecommendationSection.HERO_CAROUSEL_CODE,
                            groups = listOf(heroGroupCommand()),
                        ),
                    ),
                ),
            )
        }

        assertEquals("首页顶部轮播的展示形态必须为 CAROUSEL", error.message)
    }

    @Test
    fun `hero carousel must be the first section`() {
        val error = assertFailsWith<ParamErrorException> {
            service.create(
                99,
                createCommand(
                    sections = listOf(
                        sectionCommand(),
                        sectionCommand(
                            code = HomeRecommendationSection.HERO_CAROUSEL_CODE,
                            displayStyle = HomeRecommendationSection.DisplayStyle.CAROUSEL,
                            sortOrder = 1,
                            groups = listOf(heroGroupCommand()),
                        ),
                    ),
                ),
            )
        }

        assertEquals("首页顶部轮播必须位于第一个楼层且排序值为 0", error.message)
    }

    @Test
    fun `hero carousel requires manual selection`() {
        val error = assertFailsWith<ParamErrorException> {
            service.create(
                99,
                createCommand(
                    sections = listOf(
                        sectionCommand(
                            code = HomeRecommendationSection.HERO_CAROUSEL_CODE,
                            displayStyle = HomeRecommendationSection.DisplayStyle.CAROUSEL,
                            groups = listOf(
                                groupCommand(
                                    selectionMode = HomeRecommendationGroup.SelectionMode.AUTO,
                                    strategy = HomeRecommendationGroup.Strategy.EDITOR_PICKS,
                                ),
                            ),
                        ),
                    ),
                ),
            )
        }

        assertEquals("首页顶部轮播必须使用人工选品", error.message)
    }

    @Test
    fun `hero carousel accepts at most eight products`() {
        val items = (1L..9L).mapIndexed { index, productId ->
            AdminHomeRecommendationService.ItemCommand(productId, false, null, index)
        }

        val error = assertFailsWith<ParamErrorException> {
            service.create(
                99,
                createCommand(
                    sections = listOf(
                        sectionCommand(
                            code = HomeRecommendationSection.HERO_CAROUSEL_CODE,
                            displayStyle = HomeRecommendationSection.DisplayStyle.CAROUSEL,
                            groups = listOf(heroGroupCommand(items = items)),
                        ),
                    ),
                ),
            )
        }

        assertEquals("首页顶部轮播最多只能配置 8 个商品", error.message)
    }

    @Test
    fun `publish rejects hero carousel without effective products`() {
        val heroGroup = HomeRecommendationGroup(
            code = "hero_products",
            title = "首页顶部轮播商品",
            selectionMode = HomeRecommendationGroup.SelectionMode.MANUAL,
            strategy = HomeRecommendationGroup.Strategy.EDITOR_PICKS,
            itemLimit = HomeRecommendationSection.HERO_CAROUSEL_MAX_ITEMS,
            minimumStock = 1,
            fallbackStrategy = HomeRecommendationGroup.FallbackStrategy.NONE,
        ).apply {
            replaceItems(listOf(HomeRecommendationItem(productId = 1, sortOrder = 0)))
        }
        val heroSection = HomeRecommendationSection(
            code = HomeRecommendationSection.HERO_CAROUSEL_CODE,
            title = "Shop the featured edit.",
            displayStyle = HomeRecommendationSection.DisplayStyle.CAROUSEL,
            itemLimit = HomeRecommendationSection.HERO_CAROUSEL_MAX_ITEMS,
            sortOrder = 0,
        ).apply { replaceGroups(listOf(heroGroup)) }
        val plan = plan(id = 7).apply { replaceSections(listOf(heroSection)) }
        val resolvedGroup = HomeRecommendationService.ResolvedGroup(
            id = null,
            code = "hero_products",
            title = "首页顶部轮播商品",
            selectionMode = HomeRecommendationGroup.SelectionMode.MANUAL,
            strategy = HomeRecommendationGroup.Strategy.EDITOR_PICKS,
            minimumStock = 1,
            products = emptyList(),
        )
        `when`(planRepository.findByIdForUpdate(7)).thenReturn(plan)
        `when`(productRepository.findAllById(setOf(1L))).thenReturn(listOf(Product(id = 1)))
        `when`(homeRecommendationService.resolve(plan, 20, null, false)).thenReturn(
            resolvedPlan(
                listOf(
                    HomeRecommendationService.ResolvedSection(
                        id = null,
                        code = HomeRecommendationSection.HERO_CAROUSEL_CODE,
                        eyebrow = null,
                        title = "Shop the featured edit.",
                        subtitle = null,
                        displayStyle = HomeRecommendationSection.DisplayStyle.CAROUSEL,
                        desktopColumns = 4,
                        mobileColumns = 2,
                        linkLabel = null,
                        linkUrl = null,
                        groups = listOf(resolvedGroup),
                    ),
                ),
            ),
        )

        val error = assertFailsWith<ParamErrorException> { service.publish(99, 7, 0) }

        assertEquals("首页顶部轮播解析后没有可展示商品", error.message)
        verify(planRepository, never()).saveAndFlush(plan)
    }

    @Test
    fun `publish rejects tabs with fewer than two effective groups`() {
        val first = automaticGroup("new_arrivals")
        val second = automaticGroup("best_sellers", HomeRecommendationGroup.Strategy.BEST_SELLERS)
        val section = HomeRecommendationSection(
            code = "whats_hot",
            title = "What's hot",
            displayStyle = HomeRecommendationSection.DisplayStyle.TABS,
        ).apply { replaceGroups(listOf(first, second)) }
        val plan = plan(id = 7).apply { replaceSections(listOf(section)) }
        val oneEffectiveGroup = HomeRecommendationService.ResolvedGroup(
            id = null,
            code = "new_arrivals",
            title = "New arrivals",
            selectionMode = HomeRecommendationGroup.SelectionMode.AUTO,
            strategy = HomeRecommendationGroup.Strategy.NEW_ARRIVALS,
            minimumStock = 1,
            products = listOf(resolvedProduct()),
        )
        `when`(planRepository.findByIdForUpdate(7)).thenReturn(plan)
        `when`(homeRecommendationService.resolve(plan, 20, null, false)).thenReturn(
            resolvedPlan(
                listOf(
                    HomeRecommendationService.ResolvedSection(
                        id = null,
                        code = "whats_hot",
                        eyebrow = null,
                        title = "What's hot",
                        subtitle = null,
                        displayStyle = HomeRecommendationSection.DisplayStyle.TABS,
                        desktopColumns = 4,
                        mobileColumns = 2,
                        linkLabel = null,
                        linkUrl = null,
                        groups = listOf(oneEffectiveGroup),
                    ),
                ),
            ),
        )

        val error = assertFailsWith<ParamErrorException> { service.publish(99, 7, 0) }

        assertEquals("TABS 楼层 whats_hot 少于两个有效商品组", error.message)
        verify(planRepository, never()).saveAndFlush(plan)
    }

    @Test
    fun `immediate publish atomically offlines the previous published plan`() {
        val plan = plan(id = 7)
        val previous = plan(id = 6).apply { status = HomeRecommendationPlan.Status.PUBLISHED }
        `when`(planRepository.findByIdForUpdate(7)).thenReturn(plan)
        `when`(homeRecommendationService.resolve(plan, 20, null, false)).thenReturn(resolvedPlan(emptyList()))
        `when`(
            planRepository.findActiveForUpdate(
                HomeRecommendationPlan.Channel.CUSTOMER_WEB,
                listOf(HomeRecommendationPlan.Status.PUBLISHED, HomeRecommendationPlan.Status.SCHEDULED),
            ),
        ).thenReturn(listOf(previous))
        `when`(planRepository.saveAndFlush(plan)).thenReturn(plan)

        val published = service.publish(99, 7, 0)

        assertEquals(HomeRecommendationPlan.Status.PUBLISHED, published?.status)
        assertEquals(HomeRecommendationPlan.Status.OFFLINE, previous.status)
        assertEquals(99, previous.updatedBy)
        assertEquals(currentTime, published?.publishedAt)
        val writes = inOrder(planRepository)
        writes.verify(planRepository).lockChannel(HomeRecommendationPlan.Channel.CUSTOMER_WEB)
        writes.verify(planRepository).findByIdForUpdate(7)
    }

    @Test
    fun `future publish is scheduled without setting actual published time`() {
        val plan = plan(id = 7).apply {
            effectiveFrom = currentTime.plusHours(2)
            effectiveUntil = currentTime.plusDays(1)
        }
        `when`(planRepository.findByIdForUpdate(7)).thenReturn(plan)
        `when`(homeRecommendationService.resolve(plan, 20, null, false)).thenReturn(resolvedPlan(emptyList()))
        `when`(
            planRepository.findActiveForUpdate(
                HomeRecommendationPlan.Channel.CUSTOMER_WEB,
                listOf(HomeRecommendationPlan.Status.PUBLISHED, HomeRecommendationPlan.Status.SCHEDULED),
            ),
        ).thenReturn(emptyList())
        `when`(planRepository.saveAndFlush(plan)).thenReturn(plan)

        val scheduled = service.publish(99, 7, 0)

        assertEquals(HomeRecommendationPlan.Status.SCHEDULED, scheduled?.status)
        assertEquals(null, scheduled?.publishedAt)
    }

    @Test
    fun `future publish rejects an overlapping active interval`() {
        val plan = plan(id = 7).apply {
            effectiveFrom = currentTime.plusHours(2)
            effectiveUntil = currentTime.plusDays(1)
        }
        val existing = plan(id = 6).apply {
            status = HomeRecommendationPlan.Status.SCHEDULED
            effectiveFrom = currentTime.plusHours(3)
            effectiveUntil = currentTime.plusDays(2)
        }
        `when`(planRepository.findByIdForUpdate(7)).thenReturn(plan)
        `when`(homeRecommendationService.resolve(plan, 20, null, false)).thenReturn(resolvedPlan(emptyList()))
        `when`(
            planRepository.findActiveForUpdate(
                HomeRecommendationPlan.Channel.CUSTOMER_WEB,
                listOf(HomeRecommendationPlan.Status.PUBLISHED, HomeRecommendationPlan.Status.SCHEDULED),
            ),
        ).thenReturn(listOf(existing))

        val error = assertFailsWith<HomeRecommendationScheduleConflictException> {
            service.publish(99, 7, 0)
        }

        assertEquals("方案生效区间与已排期方案 #6 重叠", error.message)
        verify(planRepository, never()).saveAndFlush(plan)
    }

    @Test
    fun `lifecycle publishes only the latest due plan for a channel`() {
        val current = plan(id = 5).apply { status = HomeRecommendationPlan.Status.PUBLISHED }
        val older = plan(id = 6).apply {
            status = HomeRecommendationPlan.Status.SCHEDULED
            effectiveFrom = currentTime.minusHours(2)
            publishedAt = currentTime.minusDays(1)
        }
        val latest = plan(id = 7).apply {
            status = HomeRecommendationPlan.Status.SCHEDULED
            effectiveFrom = currentTime.minusHours(1)
            publishedAt = null
        }
        `when`(
            planRepository.findDueForExpiration(
                listOf(HomeRecommendationPlan.Status.SCHEDULED, HomeRecommendationPlan.Status.PUBLISHED),
                currentTime,
            ),
        ).thenReturn(emptyList())
        `when`(planRepository.findDueForPublication(HomeRecommendationPlan.Status.SCHEDULED, currentTime))
            .thenReturn(listOf(latest, older))
        `when`(homeRecommendationService.resolve(latest, useDefaultFallback = false))
            .thenReturn(resolvedPlan(emptyList()))
        `when`(
            planRepository.findActiveForUpdate(
                HomeRecommendationPlan.Channel.CUSTOMER_WEB,
                listOf(HomeRecommendationPlan.Status.PUBLISHED),
            ),
        ).thenReturn(listOf(current))

        val changed = service.synchronizeLifecycle()

        assertEquals(2, changed)
        assertEquals(HomeRecommendationPlan.Status.OFFLINE, current.status)
        assertEquals(HomeRecommendationPlan.Status.OFFLINE, older.status)
        assertEquals(HomeRecommendationPlan.Status.PUBLISHED, latest.status)
        assertEquals(currentTime, latest.publishedAt)
        verify(planRepository, times(1)).flush()
    }

    @Test
    fun `lifecycle takes the channel lock and keeps the published plan when a due hero has no eligible products`() {
        val channel = HomeRecommendationPlan.Channel.CUSTOMER_WEB
        val scheduled = plan(id = 7).apply {
            status = HomeRecommendationPlan.Status.SCHEDULED
            sections.single().code = HomeRecommendationSection.HERO_CAROUSEL_CODE
        }
        `when`(planRepository.findDueForPublication(HomeRecommendationPlan.Status.SCHEDULED, currentTime))
            .thenReturn(listOf(scheduled))
        `when`(homeRecommendationService.resolve(scheduled, useDefaultFallback = false))
            .thenReturn(resolvedPlan(emptyList()))

        assertEquals(1, service.synchronizeLifecycle())

        assertEquals(HomeRecommendationPlan.Status.OFFLINE, scheduled.status)
        assertNull(scheduled.publishedAt)
        val order = inOrder(planRepository)
        order.verify(planRepository).lockChannel(channel)
        order.verify(planRepository).findDueForPublication(HomeRecommendationPlan.Status.SCHEDULED, currentTime)
        verify(planRepository, never()).findActiveForUpdate(channel, listOf(HomeRecommendationPlan.Status.PUBLISHED))
    }

    @Test
    fun `fallback preview retains the selected plan and its version`() {
        val draft = plan(9, version = 3)
        `when`(planRepository.findById(9)).thenReturn(Optional.of(draft))
        `when`(homeRecommendationService.resolve(draft)).thenReturn(
            resolvedPlan(emptyList()).copy(planId = null, fallback = true),
        )

        val result = assertNotNull(service.preview(99, 9))

        assertEquals(9L, result.planId)
        assertEquals(3L, result.planVersion)
        assertTrue(result.fallback)
    }

    @Test
    fun `overlength section and group codes are rejected before persistence`() {
        val overlengthCode = "a".repeat(65)
        val invalidSection = assertFailsWith<ParamErrorException> {
            service.create(99, createCommand(sections = listOf(sectionCommand(code = overlengthCode))))
        }
        val invalidGroup = assertFailsWith<ParamErrorException> {
            service.create(
                99,
                createCommand(sections = listOf(sectionCommand(groups = listOf(groupCommand(code = overlengthCode))))),
            )
        }

        assertContains(invalidSection.message.orEmpty(), "第 1 个楼层")
        assertContains(invalidSection.message.orEmpty(), "64")
        assertContains(invalidGroup.message.orEmpty(), "第 1 个商品组")
        assertContains(invalidGroup.message.orEmpty(), "64")
        verifyNoInteractions(planRepository)
    }

    private fun plan(id: Long, version: Long = 0) = HomeRecommendationPlan(
        id = id,
        version = version,
        name = "Homepage",
        status = HomeRecommendationPlan.Status.DRAFT,
        effectiveFrom = currentTime.minusHours(1),
        fallbackEnabled = true,
        createdBy = 99,
        updatedBy = 99,
    ).apply {
        replaceSections(listOf(HomeRecommendationSection(code = "featured", title = "Featured").apply {
            replaceGroups(listOf(automaticGroup("featured")))
        }))
    }

    private fun automaticGroup(
        code: String,
        strategy: HomeRecommendationGroup.Strategy = HomeRecommendationGroup.Strategy.NEW_ARRIVALS,
    ) = HomeRecommendationGroup(
        code = code,
        title = code.replace('_', ' '),
        selectionMode = HomeRecommendationGroup.SelectionMode.AUTO,
        strategy = strategy,
        lookbackDays = if (strategy == HomeRecommendationGroup.Strategy.NEW_ARRIVALS) 30 else null,
        fallbackStrategy = HomeRecommendationGroup.FallbackStrategy.NONE,
    )

    private fun createCommand(
        sections: List<AdminHomeRecommendationService.SectionCommand>,
        categories: List<AdminHomeRecommendationService.CategoryCommand> = emptyList(),
    ) =
        AdminHomeRecommendationService.CreateCommand(
            name = "Homepage",
            effectiveFrom = currentTime,
            effectiveUntil = currentTime.plusDays(1),
            fallbackEnabled = true,
            deduplicateAcrossSections = true,
            categories = categories,
            sections = sections,
        )

    private fun updateCommand(expectedVersion: Long) = AdminHomeRecommendationService.UpdateCommand(
        name = "Homepage",
        effectiveFrom = currentTime,
        effectiveUntil = currentTime.plusDays(1),
        fallbackEnabled = true,
        deduplicateAcrossSections = true,
        sections = listOf(sectionCommand()),
        expectedVersion = expectedVersion,
    )

    private fun sectionCommand(
        code: String = "featured",
        displayStyle: HomeRecommendationSection.DisplayStyle = HomeRecommendationSection.DisplayStyle.GRID,
        itemLimit: Int = 8,
        sortOrder: Int = 0,
        groups: List<AdminHomeRecommendationService.GroupCommand> = listOf(groupCommand()),
    ) = AdminHomeRecommendationService.SectionCommand(
        code = code,
        eyebrow = null,
        title = "Featured",
        subtitle = null,
        displayStyle = displayStyle,
        desktopColumns = 4,
        mobileColumns = 2,
        linkLabel = null,
        linkUrl = null,
        itemLimit = itemLimit,
        hideWhenEmpty = true,
        sortOrder = sortOrder,
        groups = groups,
    )

    private fun groupCommand(
        code: String = "featured",
        selectionMode: HomeRecommendationGroup.SelectionMode = HomeRecommendationGroup.SelectionMode.AUTO,
        strategy: HomeRecommendationGroup.Strategy = HomeRecommendationGroup.Strategy.NEW_ARRIVALS,
        itemLimit: Int = 8,
        fallbackStrategy: HomeRecommendationGroup.FallbackStrategy = HomeRecommendationGroup.FallbackStrategy.NONE,
        items: List<AdminHomeRecommendationService.ItemCommand> = emptyList(),
    ) = AdminHomeRecommendationService.GroupCommand(
        code = code,
        title = "Featured",
        selectionMode = selectionMode,
        strategy = strategy,
        itemLimit = itemLimit,
        categoryId = null,
        productType = null,
        tagId = null,
        lookbackDays = if (strategy == HomeRecommendationGroup.Strategy.NEW_ARRIVALS) 30 else null,
        minimumStock = 1,
        fallbackStrategy = fallbackStrategy,
        sortOrder = 0,
        items = items,
    )

    private fun heroGroupCommand(
        items: List<AdminHomeRecommendationService.ItemCommand> = listOf(
            AdminHomeRecommendationService.ItemCommand(1, false, null, 0),
        ),
    ) = groupCommand(
        code = "hero_products",
        selectionMode = HomeRecommendationGroup.SelectionMode.MANUAL,
        strategy = HomeRecommendationGroup.Strategy.EDITOR_PICKS,
        itemLimit = HomeRecommendationSection.HERO_CAROUSEL_MAX_ITEMS,
        fallbackStrategy = HomeRecommendationGroup.FallbackStrategy.NONE,
        items = items,
    )

    private fun resolvedProduct() = HomeRecommendationService.ResolvedProduct(
        product = HomeRecommendationService.ProductData(
            id = 1,
            productType = "SWIMWEAR",
            categoryId = null,
            name = "Product",
            status = top.foxball.shopmall.entity.jdbc.Product.Status.ACTIVE,
            highlights = emptyList(),
            materials = emptyList(),
            images = emptyList(),
            attributes = emptyList(),
            fitSense = null,
            description = null,
            designAndExtras = emptyList(),
            careInstructions = emptyList(),
            tags = emptyList(),
            score = null,
            variants = emptyList(),
            createdAt = null,
            updatedAt = null,
        ),
        badge = null,
        context = HomeRecommendationService.RecommendationContext(
            requestId = "rec_test",
            planId = 7,
            sectionCode = "whats_hot",
            groupCode = "new_arrivals",
            strategy = HomeRecommendationGroup.Strategy.NEW_ARRIVALS,
            position = 1,
        ),
    )

    private fun resolvedPlan(sections: List<HomeRecommendationService.ResolvedSection>) =
        HomeRecommendationService.ResolvedPlan(
            planId = 7,
            planVersion = 0,
            requestId = "rec_test",
            generatedAt = currentTime,
            expiresAt = currentTime.plusMinutes(1),
            sections = sections,
            fallback = false,
        )
}
