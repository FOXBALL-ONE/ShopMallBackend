package top.foxball.shopmall.service.impl

import org.springframework.stereotype.Service
import org.springframework.orm.ObjectOptimisticLockingFailureException
import org.springframework.transaction.annotation.Transactional
import top.foxball.shopmall.entity.jdbc.Product
import top.foxball.shopmall.entity.jdbc.ProductVariant
import top.foxball.shopmall.entity.jdbc.ProductVariantAttribute
import top.foxball.shopmall.handler.ParamErrorException
import top.foxball.shopmall.repository.OrderItemRepository
import top.foxball.shopmall.repository.ProductRepository
import top.foxball.shopmall.repository.ProductTypeRepository
import top.foxball.shopmall.repository.ProductVariantRepository
import top.foxball.shopmall.repository.ShoppingCartRepository
import top.foxball.shopmall.service.AttributeValidationService
import top.foxball.shopmall.service.OptionSignatureService
import top.foxball.shopmall.service.ProductVariantInput
import top.foxball.shopmall.service.ProductVariantService
import java.math.BigDecimal

@Service
@Transactional(readOnly = true)
class ProductVariantServiceImpl(
    private val productRepository: ProductRepository,
    private val variantRepository: ProductVariantRepository,
    private val shoppingCartRepository: ShoppingCartRepository,
    private val orderItemRepository: OrderItemRepository,
    private val attributeValidationService: AttributeValidationService,
    private val optionSignatureService: OptionSignatureService,
    private val productTypeRepository: ProductTypeRepository,
) : ProductVariantService {
    override fun list(productId: Long): List<ProductVariant> =
        variantRepository.findAllByProduct_IdOrderByDisplayOrderAscIdAsc(productId).onEach { it.attributes.size }

    @Transactional
    override fun create(productId: Long, input: ProductVariantInput): ProductVariant? {
        val product = lockProduct(productId) ?: return null
        if (product.deletedAt != null) throw ParamErrorException("已删除商品不能新增 SKU")
        if (input.id != null) throw ParamErrorException("新增 SKU 不能包含 id")
        if (variantRepository.countByProduct_Id(productId) >= 200) throw ParamErrorException("商品最多包含 200 个 SKU")
        val normalized = normalize(input, requireNotNull(product.productType?.id))
        if (variantRepository.existsBySku(normalized.sku)) throw ParamErrorException("SKU 已存在")
        if (variantRepository.existsByProduct_IdAndOptionSignature(productId, normalized.optionSignature)) {
            throw ParamErrorException("SKU 规格组合已存在")
        }
        product.addVariant(normalized)
        product.markUpdated()
        return variantRepository.saveAndFlush(normalized)
    }

    @Transactional
    override fun update(variantId: Long, version: Long, input: ProductVariantInput): ProductVariant? {
        val product = lockProductForVariant(variantId) ?: return null
        if (version < 0) throw ParamErrorException("商品版本必须是大于或等于 0 的整数")
        if (product.version != version) {
            throw ObjectOptimisticLockingFailureException(Product::class.java, requireNotNull(product.id))
        }
        val variant = variantRepository.findDetailedById(variantId) ?: return null
        if (input.sku.trim().uppercase() != variant.sku) throw ParamErrorException("SKU 创建后不能修改")
        if (product.deletedAt != null) throw ParamErrorException("已删除商品不能编辑 SKU")
        val normalized = normalize(input, requireNotNull(product.productType?.id), variant)
        requireUnchangedStockIdentity(variant, normalized)
        if (normalized.status == ProductVariant.Status.INACTIVE && variant.status == ProductVariant.Status.ACTIVE &&
            product.status == Product.Status.ACTIVE &&
            variantRepository.countByProduct_IdAndStatus(requireNotNull(product.id), ProductVariant.Status.ACTIVE) <= 1
        ) {
            throw ParamErrorException("已上架商品至少需要一个启用 SKU")
        }
        if (variantRepository.existsByProduct_IdAndOptionSignatureAndIdNot(requireNotNull(product.id), normalized.optionSignature, variantId)) {
            throw ParamErrorException("SKU 规格组合已存在")
        }
        variant.attributes.clear()
        variantRepository.flush()
        variant.size = normalized.size
        variant.color = normalized.color
        variant.price = normalized.price
        variant.status = normalized.status
        variant.displayOrder = normalized.displayOrder
        variant.attributes.addAll(normalized.attributes)
        variant.optionSignature = normalized.optionSignature
        product.markUpdated()
        return variantRepository.saveAndFlush(variant)
    }

    @Transactional
    override fun updateStatus(variantId: Long, status: ProductVariant.Status): ProductVariant? {
        val product = lockProductForVariant(variantId) ?: return null
        val variant = variantRepository.findById(variantId).orElse(null) ?: return null
        if (product.deletedAt != null) throw ParamErrorException("已删除商品不能编辑 SKU")
        if (status == ProductVariant.Status.INACTIVE && variant.status != ProductVariant.Status.INACTIVE &&
            variantRepository.countByProduct_IdAndStatus(requireNotNull(product.id), ProductVariant.Status.ACTIVE) <= 1 &&
            product.status == Product.Status.ACTIVE
        ) {
            throw ParamErrorException("已上架商品至少需要一个启用 SKU")
        }
        variant.status = status
        product.markUpdated()
        return variantRepository.saveAndFlush(variant)
    }

    @Transactional
    override fun replaceAll(productId: Long, inputs: List<ProductVariantInput>): List<ProductVariant>? {
        val product = lockProduct(productId) ?: return null
        if (product.deletedAt != null) throw ParamErrorException("已删除商品不能编辑 SKU")
        if (inputs.size !in 1..200) throw ParamErrorException("商品必须包含 1 至 200 个 SKU")
        val inputIds = inputs.mapNotNull(ProductVariantInput::id)
        if (inputIds.distinct().size != inputIds.size) throw ParamErrorException("SKU id 不能重复")

        // 与下单一致，先锁商品，再按 ID 加锁 SKU。移除前在锁内检查订单引用。
        val existing = variantRepository.findAllByProductIdsForUpdate(listOf(productId))
        existing.forEach { it.attributes.size }
        val existingById = existing.associateBy { requireNotNull(it.id) }
        if (inputIds.any { it !in existingById }) throw ParamErrorException("包含不属于当前商品的 SKU")

        val normalized = inputs.map { input ->
            input to normalize(input, requireNotNull(product.productType?.id), input.id?.let(existingById::get))
        }
        if (normalized.map { it.second.sku }.distinct().size != normalized.size) throw ParamErrorException("SKU 不能重复")
        if (normalized.map { it.second.optionSignature }.distinct().size != normalized.size) {
            throw ParamErrorException("SKU 规格组合不能重复")
        }
        if (product.status == Product.Status.ACTIVE &&
            normalized.none { it.second.status == ProductVariant.Status.ACTIVE }
        ) {
            throw ParamErrorException("已上架商品至少需要一个启用 SKU")
        }

        normalized.forEach { (input, target) ->
            val current = input.id?.let(existingById::get)
            if (current == null) {
                if (variantRepository.existsBySku(target.sku)) throw ParamErrorException("SKU 已存在: ${target.sku}")
            } else if (current.sku != target.sku) {
                throw ParamErrorException("SKU 创建后不能修改")
            } else {
                requireUnchangedStockIdentity(current, target)
            }
        }

        val retainedIds = inputIds.toSet()
        val removed = existing.filter { requireNotNull(it.id) !in retainedIds }
        requireDeletable(removed)

        // 临时签名不属于 SHA-256 的有效值域，允许 A/B 交换以及新增 SKU 接管移除 SKU 的规格。
        existing.forEach { current ->
            current.optionSignature = "replacing:${requireNotNull(current.id)}"
            current.attributes.clear()
        }
        variantRepository.flush()
        normalized.forEach { (input, target) ->
            val current = input.id?.let(existingById::get)
            if (current == null) {
                product.addVariant(target)
            } else {
                current.size = target.size
                current.color = target.color
                current.price = target.price
                current.status = target.status
                current.displayOrder = target.displayOrder
                current.attributes.addAll(target.attributes)
                current.optionSignature = target.optionSignature
            }
        }
        removed.forEach { variant ->
            product.removeVariant(variant)
            variantRepository.delete(variant)
        }
        product.markUpdated()
        productRepository.saveAndFlush(product)
        return variantRepository.findAllByProduct_IdOrderByDisplayOrderAscIdAsc(productId).onEach { it.attributes.size }
    }

    @Transactional
    override fun updateStatuses(variantIds: Collection<Long>, status: ProductVariant.Status): Int {
        val distinctIds = variantIds.distinct().sorted()
        if (distinctIds.isEmpty()) return 0
        val productIdsByVariant = distinctIds.associateWith { variantId ->
            variantRepository.findProductIdById(variantId) ?: throw ParamErrorException("包含不存在的 SKU")
        }
        val productIds = productIdsByVariant.values.distinct().sorted()
        val products = productRepository.findAllByIdForUpdate(productIds)
        if (products.size != productIds.size) throw ParamErrorException("包含不存在的商品")
        if (products.any { it.deletedAt != null }) throw ParamErrorException("已删除商品不能编辑 SKU")
        val variants = variantRepository.findAllByIdForUpdate(distinctIds)
        if (variants.size != distinctIds.size) throw ParamErrorException("包含不存在的 SKU")
        val targetIds = distinctIds.toSet()
        products.forEach { product ->
            val productId = requireNotNull(product.id)
            val productVariants = variantRepository.findAllByProduct_IdOrderByDisplayOrderAscIdAsc(productId)
            if (product.status == Product.Status.ACTIVE &&
                productVariants.none { variant ->
                    if (requireNotNull(variant.id) in targetIds) status == ProductVariant.Status.ACTIVE
                    else variant.status == ProductVariant.Status.ACTIVE
                }
            ) {
                throw ParamErrorException("已上架商品至少需要一个启用 SKU")
            }
        }
        variants.forEach { it.status = status }
        products.forEach(Product::markUpdated)
        variantRepository.saveAllAndFlush(variants)
        return variants.size
    }

    @Transactional
    override fun delete(variantId: Long): Boolean {
        val product = lockProductForVariant(variantId) ?: return false
        if (product.deletedAt != null) throw ParamErrorException("已删除商品不能编辑 SKU")
        val variant = variantRepository.findAllByIdForUpdate(listOf(variantId)).singleOrNull() ?: return false
        val productId = requireNotNull(product.id)
        if (variantRepository.findAllByProduct_IdOrderByDisplayOrderAscIdAsc(productId).size <= 1) {
            throw ParamErrorException("商品至少需要保留一个 SKU")
        }
        if (product.status == Product.Status.ACTIVE &&
            variant.status == ProductVariant.Status.ACTIVE &&
            variantRepository.countByProduct_IdAndStatus(productId, ProductVariant.Status.ACTIVE) <= 1
        ) {
            throw ParamErrorException("已上架商品至少需要一个启用 SKU")
        }
        requireDeletable(listOf(variant))
        variant.product?.removeVariant(variant)
        product.markUpdated()
        variantRepository.delete(variant)
        variantRepository.flush()
        return true
    }

    private fun lockProductForVariant(variantId: Long) =
        variantRepository.findProductIdById(variantId)?.let(::lockProduct)

    private fun requireDeletable(variants: Collection<ProductVariant>) {
        for (variant in variants) {
            val variantId = requireNotNull(variant.id)
            if (shoppingCartRepository.existsItemByVariantId(variantId)) throw ParamErrorException("SKU 仍在购物车中，只能停用")
            if (orderItemRepository.existsByVariantId(variantId)) throw ParamErrorException("SKU 已被订单使用，只能停用")
        }
        val stocked = variants.firstOrNull { it.warehouseVolume != 0 }
        if (stocked != null) {
            throw ParamErrorException("SKU ${stocked.sku} 的库存为 ${stocked.warehouseVolume}，请先将库存调整为 0 再删除")
        }
    }

    private fun requireUnchangedStockIdentity(current: ProductVariant, target: ProductVariant) {
        val changed = current.color != target.color || current.size != target.size ||
            current.attributes.associate { it.code to it.value } != target.attributes.associate { it.code to it.value }
        if (changed && (current.warehouseVolume > 0 || orderItemRepository.existsByVariantId(requireNotNull(current.id)))) {
            throw ParamErrorException("有库存或已被订单引用的 SKU 不能修改颜色、尺码或规格属性，请新建 SKU")
        }
    }

    private fun lockProduct(productId: Long): Product? {
        val typeId = productRepository.findProductTypeIdById(productId) ?: return null
        productTypeRepository.findByIdForUpdate(typeId) ?: throw ParamErrorException("商品类型不存在")
        return productRepository.findByIdForUpdate(productId)
    }

    private fun normalize(input: ProductVariantInput, typeId: Long, existing: ProductVariant? = null): ProductVariant {
        val sku = input.sku.trim().uppercase()
        if (!SKU.matches(sku)) throw ParamErrorException("SKU 格式无效")
        val size = input.size?.trim()?.uppercase()?.takeIf(String::isNotEmpty)
        if ((size?.length ?: 0) > 30) throw ParamErrorException("SKU 尺码不能超过 30 个字符")
        val color = input.color.trim()
        if (color.isEmpty() || color.length > 50) throw ParamErrorException("SKU 颜色无效")
        if (input.price <= BigDecimal.ZERO || input.price.scale() > 2 || input.price.precision() - input.price.scale() > 8) {
            throw ParamErrorException("SKU 价格必须是大于 0 的 USD 金额且最多两位小数")
        }
        if ((existing == null && input.warehouseVolume < 0) || input.displayOrder < 0) {
            throw ParamErrorException("新 SKU 库存和排序值不能小于 0")
        }
        val attributes = attributeValidationService.validateVariant(
            typeId,
            input.attributes.map { ProductVariantAttribute(it.code, it.value) },
            existing?.attributes?.toList().orEmpty(),
            preserveExistingSpec = existing != null && existing.size == size && existing.color == color,
        )
        return ProductVariant(
            sku = sku,
            size = size,
            color = color,
            price = input.price.setScale(2),
            warehouseVolume = existing?.warehouseVolume ?: input.warehouseVolume,
            displayOrder = input.displayOrder,
            status = input.status,
            attributes = attributes.toMutableList(),
            optionSignature = optionSignatureService.generate(size, color, attributes),
        )
    }

    private companion object {
        val SKU = Regex("^[A-Z0-9][A-Z0-9._-]{0,63}$")
    }
}
