package top.foxball.shopmall.repository

import org.springframework.data.jpa.repository.EntityGraph
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import jakarta.persistence.LockModeType
import top.foxball.shopmall.entity.jdbc.ProductCategory

interface ProductCategoryRepository : JpaRepository<ProductCategory, Long> {
    /** All hierarchy mutations acquire the same ordered row locks before reading parents. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from ProductCategory c order by c.id")
    fun findAllForUpdate(): List<ProductCategory>

    @EntityGraph(attributePaths = ["parent"])
    fun findAllByOrderByDisplayOrderAscNameAsc(): List<ProductCategory>

    @EntityGraph(attributePaths = ["parent"])
    fun findAllByStatusOrderByDisplayOrderAscNameAsc(status: ProductCategory.Status): List<ProductCategory>

    @Query(
        value = "with recursive category_tree (id) as (" +
            "select id from product_categories where id = :categoryId " +
            "union all " +
            "select c.id from product_categories c join category_tree t on c.parent_id = t.id" +
            ") select id from category_tree",
        nativeQuery = true,
    )
    fun findDescendantIds(@Param("categoryId") categoryId: Long): List<Long>

    fun existsByCode(code: String): Boolean

    fun existsByParent_Id(parentId: Long): Boolean
}
