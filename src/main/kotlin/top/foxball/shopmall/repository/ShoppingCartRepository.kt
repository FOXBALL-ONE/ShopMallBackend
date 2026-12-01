package top.foxball.shopmall.repository

import org.springframework.data.jpa.repository.EntityGraph
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import top.foxball.shopmall.entity.jdbc.ShoppingCart

interface ShoppingCartRepository : JpaRepository<ShoppingCart, Long> {
    /** 一次加载购物车、明细、SKU 与 SPU 基础字段，供只读展示使用。 */
    @EntityGraph(attributePaths = ["items", "items.variant", "items.variant.product", "items.variant.product.productType"])
    fun findDetailedByCustomerId(customerId: Long): ShoppingCart?

    /** 只锁购物车根记录。锁等待结束后再用另一条查询加载明细。 */
    @Query(value = "select id from shopping_carts where customer_id = :customerId for update", nativeQuery = true)
    fun lockCartIdByCustomerId(@Param("customerId") customerId: Long): Long?

    @Query("select item.id from CartItem item where item.cart.id = :cartId")
    fun findItemIdsByCartId(@Param("cartId") cartId: Long): List<Long>

    /** 商品清理与购物车写入共用购物车根记录锁，批量删除明细前先等待顾客写事务完成。 */
    @Query(
        value = "select c.id from shopping_carts c " +
            "where exists (select 1 from shopping_cart_items i join product_variants v on v.id = i.variant_id " +
            "where i.cart_id = c.id and v.product_id in (:productIds)) " +
            "order by c.id for update",
        nativeQuery = true,
    )
    fun lockCartIdsByProductIdsForUpdate(@Param("productIds") productIds: Collection<Long>): List<Long>

    /** 查找购物车明细所属用户，用于把跨用户操作返回为 403。 */
    @Query("select c.customer.id from ShoppingCart c join c.items item where item.id = :itemId")
    fun findCustomerIdByItemId(@Param("itemId") itemId: Long): Long?

    fun deleteByCustomerId(customerId: Long)

    fun deleteAllByCustomerIdIn(customerIds: Collection<Long>)

    @Query("select (count(i) > 0) from CartItem i where i.variant.id = :variantId")
    fun existsItemByVariantId(@Param("variantId") variantId: Long): Boolean
}
