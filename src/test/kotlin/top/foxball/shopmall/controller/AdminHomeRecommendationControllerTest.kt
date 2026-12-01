package top.foxball.shopmall.controller

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.json.JsonMapper
import top.foxball.shopmall.controller.admin.AdminHomeRecommendationController
import top.foxball.shopmall.entity.jdbc.HomeRecommendationPlan
import top.foxball.shopmall.handler.GlobalExceptionHandler
import top.foxball.shopmall.service.AdminHomeRecommendationService
import top.foxball.shopmall.shared.ResponseBuilder
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AdminHomeRecommendationControllerTest {
    private val plan = HomeRecommendationPlan(id = 7)
    private val createdCommands = mutableListOf<AdminHomeRecommendationService.CreateCommand>()
    private val service = mock(AdminHomeRecommendationService::class.java) {
        when (it.method.name) {
            "create" -> {
                createdCommands.add(it.getArgument(1))
                plan
            }
            "update" -> plan
            else -> null
        }
    }
    private val mockMvc = MockMvcBuilders.standaloneSetup(
        AdminHomeRecommendationController(service, JsonMapper(), ResponseBuilder()),
    )
        .setControllerAdvice(GlobalExceptionHandler())
        .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
        .build()
    private val path = "/admin/api/home-recommendations/plans"

    @BeforeEach
    fun signIn() {
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken(99L, null)
    }

    @AfterEach
    fun signOut() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `invalid explicit filters and limits never reach create or update`() {
        val invalidGroups = listOf(
            "category_id" to ""","category_id":"not-a-category"""",
            "tag_id" to ""","tag_id":"9223372036854775808"""",
            "item_limit" to ""","item_limit":"many"""",
            "minimum_stock" to ""","minimum_stock":null""",
            "tag_id" to ""","tag_id":0""",
            "item_limit" to ""","item_limit":25""",
        )
        val invalidSections = invalidGroups.map { (field, group) -> field to sections(group = group) } +
            ("item_limit" to sections(section = ""","item_limit":1.5"""))

        invalidSections.forEach { (field, payload) ->
            val create = post(path)
            val update = put("$path/7").param("expected_version", "0")
            for (request in listOf(create, update)) {
                mockMvc.perform(
                    request.param("name", "Homepage")
                        .param("effective_from", "2026-12-01T12:00:00")
                        .param("sections", payload),
                )
                    .andExpect(status().isBadRequest)
                    .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(field)))
            }
        }
        verifyNoInteractions(service)
    }

    @Test
    fun `omitted quantities receive defaults and null clears optional filters`() {
        mockMvc.perform(
            post(path).param("name", "Homepage")
                .param("effective_from", "2026-12-01T12:00:00")
                .param("sections", sections(group = ""","category_id":null,"tag_id":null""")),
        ).andExpect(status().isCreated)

        val section = createdCommands.single().sections.single()
        val group = section.groups.single()
        assertEquals(8, section.itemLimit)
        assertEquals(8, group.itemLimit)
        assertEquals(1, group.minimumStock)
        assertNull(group.categoryId)
        assertNull(group.tagId)
    }

    private fun sections(section: String = "", group: String = "") = """
        [{"code":"featured","title":"Featured","display_style":"GRID"$section,"groups":[
          {"code":"top","selection_mode":"AUTO","strategy":"BEST_SELLERS"$group}
        ]}]
    """.trimIndent()
}
