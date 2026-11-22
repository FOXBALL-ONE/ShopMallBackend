package top.foxball.shopmall.repository

import org.springframework.data.jpa.repository.EntityGraph
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import jakarta.persistence.LockModeType
import top.foxball.shopmall.entity.jdbc.ProductType

interface ProductTypeRepository : JpaRepository<ProductType, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from ProductType t where t.id = :id")
    fun findByIdForUpdate(@Param("id") id: Long): ProductType?

    fun findAllByOrderByDisplayOrderAscCodeAsc(): List<ProductType>

    fun findAllByActiveTrueOrderByDisplayOrderAscCodeAsc(): List<ProductType>

    @EntityGraph(attributePaths = ["attributeDefinitions", "attributeDefinitions.allowedValues"])
    fun findDetailedById(id: Long): ProductType?

    @EntityGraph(attributePaths = ["attributeDefinitions", "attributeDefinitions.allowedValues"])
    fun findDetailedByCode(code: String): ProductType?

    fun existsByCode(code: String): Boolean
}
