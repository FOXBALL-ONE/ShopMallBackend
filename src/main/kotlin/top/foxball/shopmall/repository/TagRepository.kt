package top.foxball.shopmall.repository

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import top.foxball.shopmall.entity.jdbc.Tag

interface TagRepository : JpaRepository<Tag, Long> {
    fun findAllByActiveTrueOrderBySortOrderAscNameAsc(): List<Tag>

    fun findByIdAndActiveTrue(id: Long): Tag?

    fun existsByNameAndIdNot(name: String, id: Long): Boolean

    fun existsByName(name: String): Boolean

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from Tag t where t.id in :ids order by t.id")
    fun findAllByIdForUpdate(@Param("ids") ids: Collection<Long>): List<Tag>
}
