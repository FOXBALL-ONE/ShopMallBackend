package top.foxball.shopmall.service

import org.springframework.stereotype.Service
import top.foxball.shopmall.entity.jdbc.AttributeScope
import top.foxball.shopmall.entity.jdbc.AttributeValueType
import top.foxball.shopmall.entity.jdbc.MAX_PRODUCT_ATTRIBUTES
import top.foxball.shopmall.entity.jdbc.MAX_VARIANT_ATTRIBUTES
import top.foxball.shopmall.entity.jdbc.ProductAttribute
import top.foxball.shopmall.entity.jdbc.ProductAttributeDefinition
import top.foxball.shopmall.entity.jdbc.ProductVariantAttribute
import top.foxball.shopmall.repository.ProductAttributeDefinitionRepository
import top.foxball.shopmall.handler.ParamErrorException

@Service
class AttributeValidationService(
    private val definitionRepository: ProductAttributeDefinitionRepository,
) {
    fun validateProduct(
        typeId: Long,
        values: Collection<ProductAttribute>,
        existing: Collection<ProductAttribute> = emptyList(),
    ): List<ProductAttribute> {
        val definitions = definitions(typeId, AttributeScope.PRODUCT)
        return validateCodesAndValues(
            definitions, values.map { it.code to it.value }, existing.map { it.code to it.value }, MAX_PRODUCT_ATTRIBUTES,
        ).map { ProductAttribute(it.first, it.second) }
    }

    fun validateVariant(
        typeId: Long,
        values: Collection<ProductVariantAttribute>,
        existing: Collection<ProductVariantAttribute> = emptyList(),
        preserveExistingSpec: Boolean = false,
    ): List<ProductVariantAttribute> {
        val definitions = definitions(typeId, AttributeScope.VARIANT)
        val normalized = validateCodesAndValues(
            definitions, values.map { it.code to it.value }, existing.map { it.code to it.value }, MAX_VARIANT_ATTRIBUTES,
            preserveExistingSpec,
        )
        return normalized.map { ProductVariantAttribute(it.first, it.second) }
    }

    private fun definitions(typeId: Long, scope: AttributeScope): Map<String, ProductAttributeDefinition> =
        definitionRepository.findAllByProductType_IdOrderByDisplayOrderAscCodeAsc(typeId)
            .filter { it.scope == scope }
            .associateBy { it.code }

    private fun validateCodesAndValues(
        definitions: Map<String, ProductAttributeDefinition>,
        values: List<Pair<String, String>>,
        existing: List<Pair<String, String>>,
        maxCount: Int,
        preserveExistingSpec: Boolean = false,
    ): List<Pair<String, String>> {
        if (values.size > maxCount) throw ParamErrorException("属性数量不能超过 $maxCount 个")
        val normalizedCodes = values.map { it.first.trim().lowercase() to it.second.trim() }
        val originalValues = existing.associate { it.first to it.second }
        if (normalizedCodes.any { it.first.isBlank() || it.second.isBlank() }) throw ParamErrorException("属性 code 和 value 不能为空")
        if (normalizedCodes.map { it.first }.distinct().size != normalizedCodes.size) throw ParamErrorException("属性 code 不能重复")
        val normalizedValues = normalizedCodes.map { (code, rawValue) ->
            val definition = definitions[code] ?: throw ParamErrorException("属性未定义: $code")
            if (!definition.active) {
                if (originalValues[code] != rawValue) throw ParamErrorException("已停用属性 $code 只能保留已有值，不能新增或修改")
                return@map code to rawValue
            }
            if (rawValue.length > 1000) throw ParamErrorException("属性 $code 不能超过 1000 个字符")
            val value = when (definition.valueType) {
                AttributeValueType.STRING -> rawValue
                AttributeValueType.BOOLEAN -> rawValue.lowercase().also {
                    if (it != "true" && it != "false") throw ParamErrorException("属性 $code 必须为 true 或 false")
                }
                AttributeValueType.INTEGER -> rawValue.toLongOrNull()?.toString()
                    ?: throw ParamErrorException("属性 $code 必须为整数")
                AttributeValueType.DECIMAL -> {
                    val decimal = rawValue.toBigDecimalOrNull() ?: throw ParamErrorException("属性 $code 必须为十进制数字")
                    if (decimal.scale() !in -1000..1000 || decimal.precision() > 1000) {
                        throw ParamErrorException("属性 $code 的数字精度和小数位数不能超过 1000 位")
                    }
                    decimal.stripTrailingZeros().toPlainString()
                }
                AttributeValueType.ENUM -> rawValue.uppercase().also {
                    if (it !in definition.allowedValues) throw ParamErrorException("属性 $code 值不在允许范围内")
                }
            }
            if (value.length > 1000) throw ParamErrorException("属性 $code 不能超过 1000 个字符")
            if (definition.valueType == AttributeValueType.STRING &&
                definition.maxLength != null && value.length > definition.maxLength!!
            ) {
                throw ParamErrorException("属性 $code 不能超过 ${definition.maxLength} 个字符")
            }
            code to value
        }
        val retained = existing.filter { (code, _) ->
            definitions[code]?.active == false && normalizedValues.none { it.first == code }
        }
        val result = normalizedValues + retained
        val resultByCode = result.toMap()
        // 存量 SKU 维持完整规格时，允许继续缺少后来设为必填的属性。
        if (!preserveExistingSpec || resultByCode != originalValues) {
            definitions.values.filter { it.active && it.required }.forEach { definition ->
                if (definition.code !in resultByCode) throw ParamErrorException("缺少必填属性: ${definition.code}")
            }
        }
        if (result.size > maxCount) throw ParamErrorException("属性数量不能超过 $maxCount 个")
        return result
    }
}
