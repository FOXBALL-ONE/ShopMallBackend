package top.foxball.shopmall.repository

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import top.foxball.shopmall.entity.jdbc.StoredFile
import java.util.UUID

/** 文件元数据查询；文件所有权由服务层校验。 */
interface StoredFileRepository : JpaRepository<StoredFile, UUID> {
    @Query(
        "select f from StoredFile f where f.ownerId = :ownerId and not exists " +
            "(select a.id from SupportTicketMessageAttachment a where a.file.id = f.id) " +
            "order by f.createdAt desc",
    )
    fun findAllDownloadableByOwnerId(@Param("ownerId") ownerId: Long, pageable: Pageable): Page<StoredFile>

    fun findAllByIdInAndOwnerId(ids: Collection<UUID>, ownerId: Long): List<StoredFile>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select f from StoredFile f where f.id in :ids order by f.id")
    fun findAllByIdForUpdate(@Param("ids") ids: Collection<UUID>): List<StoredFile>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select f from StoredFile f where f.ownerId in :ownerIds order by f.id")
    fun findAllByOwnerIdForUpdate(@Param("ownerIds") ownerIds: Collection<Long>): List<StoredFile>

    @Query(
        value = """
            select distinct f.* from file_metadata f
            where f.id in (:ids) and (
                exists (
                    select 1 from products_images i
                    where i.image_url ~* concat('(^|/)api/product-(images|videos)/', cast(f.id as varchar), '([?#]|$)')
                ) or exists (
                    select 1 from products p
                    where p.video_url ~* concat('(^|/)api/product-(images|videos)/', cast(f.id as varchar), '([?#]|$)')
                ) or exists (
                    select 1 from order_items i
                    where i.product_snapshot ~* concat(
                        'api/product-images/',
                        cast(f.id as varchar),
                        '([?#"]|$)'
                    )
                )
            )
        """,
        nativeQuery = true,
    )
    fun findReferencedProductMediaFiles(@Param("ids") ids: Collection<UUID>): List<StoredFile>

    fun findReferencedProductMediaIds(ids: Collection<UUID>): Set<UUID> =
        findReferencedProductMediaFiles(ids).mapTo(linkedSetOf(), StoredFile::id)

    @Query(
        value = """
            select u.avatar from users u where exists (
                select 1 from file_metadata f where f.id in (:ids)
                and u.avatar ~* concat('(^|/)api/product-images/', cast(f.id as varchar), '([?#]|$)')
            )
            union
            select c.image_url from home_recommendation_categories c where exists (
                select 1 from file_metadata f where f.id in (:ids)
                and c.image_url ~* concat('(^|/)api/product-images/', cast(f.id as varchar), '([?#]|$)')
            )
        """,
        nativeQuery = true,
    )
    fun findCandidateAvatarOrHomeCategoryImageUrls(@Param("ids") ids: Collection<UUID>): List<String>

    @Query("select distinct a.file.id from SupportTicketMessageAttachment a where a.file.id in :ids")
    fun findReferencedTicketAttachmentIds(@Param("ids") ids: Collection<UUID>): Set<UUID>
}
