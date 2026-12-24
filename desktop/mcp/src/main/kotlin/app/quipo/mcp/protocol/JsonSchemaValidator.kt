package app.quipo.mcp.protocol

import java.math.BigDecimal
import java.math.BigInteger

/** 带 JSON 路径（如 `$.title`、`$.items[0].id`）的输入校验错误。 */
class JsonSchemaValidationException(
    val path: String,
    message: String
) : IllegalArgumentException("$path: $message")

/**
 * 面向 MCP 工具入参的 JSON Schema 子集校验器。
 *
 * 支持的关键字：
 * - 通用：`type`（字符串或字符串数组）、`enum`、`const`
 * - object：`properties`、`required`、`additionalProperties`（false / schema）、
 *   `minProperties`、`maxProperties`
 * - array：`items`（单个 schema 或 tuple 数组）、`minItems`、`maxItems`、`uniqueItems`
 * - string：`minLength`、`maxLength`（按 Unicode code point 计数）、`pattern`
 * - number/integer：`minimum`、`maximum`、`exclusiveMinimum`、`exclusiveMaximum`、
 *   `multipleOf`
 *
 * 未列出的关键字会被忽略（JSON Schema 允许注解类/未知关键字）。校验失败抛出
 * [JsonSchemaValidationException]，消息只包含路径和约束，不回显实际值。
 */
object JsonSchemaValidator {

    fun validate(schema: Map<String, Any?>, value: Any?, path: String = "$") {
        validateType(schema, value, path)
        validateEnumAndConst(schema, value, path)

        when (value) {
            is Map<*, *> -> validateObject(schema, value, path)
            is List<*> -> validateArray(schema, value, path)
            is String -> validateString(schema, value, path)
            is Number -> validateNumber(schema, value, path)
        }
    }

    fun isValid(schema: Map<String, Any?>, value: Any?, path: String = "$"): Boolean =
        try {
            validate(schema, value, path)
            true
        } catch (_: JsonSchemaValidationException) {
            false
        }

    private fun validateType(schema: Map<String, Any?>, value: Any?, path: String) {
        val types = typeNames(schema["type"]) ?: return
        if (types.isEmpty()) return
        if (types.none { matchesType(value, it) }) {
            throw JsonSchemaValidationException(path, "expected type ${types.joinToString(" or ")}")
        }
    }

    private fun typeNames(raw: Any?): List<String>? = when (raw) {
        null -> null
        is String -> listOf(raw)
        is Iterable<*> -> raw.mapNotNull { it as? String }
        else -> null
    }

    private fun matchesType(value: Any?, type: String): Boolean = when (type) {
        "null" -> value == null
        "boolean" -> value is Boolean
        "object" -> value is Map<*, *>
        "array" -> value is List<*>
        "string" -> value is String
        "number" -> value is Number
        "integer" -> isInteger(value)
        else -> false
    }

    private fun isInteger(value: Any?): Boolean = when (value) {
        is Byte, is Short, is Int, is Long, is BigInteger -> true
        is Float -> value.isFinite() && value % 1f == 0f
        is Double -> value.isFinite() && value % 1.0 == 0.0
        is BigDecimal -> value.stripTrailingZeros().scale() <= 0
        else -> false
    }

    private fun validateEnumAndConst(schema: Map<String, Any?>, value: Any?, path: String) {
        val enumValues = schema["enum"] as? Iterable<*> ?: emptyList<Any?>()
        if (enumValues.any() && enumValues.none { jsonEquals(it, value) }) {
            throw JsonSchemaValidationException(path, "value is not one of the allowed enum values")
        }
        if (schema.containsKey("const") && !jsonEquals(schema["const"], value)) {
            throw JsonSchemaValidationException(path, "value does not equal const")
        }
    }

    private fun validateObject(schema: Map<String, Any?>, value: Map<*, *>, path: String) {
        val properties = schema["properties"] as? Map<*, *> ?: emptyMap<Any?, Any?>()

        (schema["required"] as? Iterable<*>)?.forEach { required ->
            if (required is String && !value.containsKey(required)) {
                throw JsonSchemaValidationException(child(path, required), "required property is missing")
            }
        }

        val minProperties = (schema["minProperties"] as? Number)?.toLong()
        if (minProperties != null && value.size < minProperties) {
            throw JsonSchemaValidationException(path, "object has fewer than $minProperties properties")
        }
        val maxProperties = (schema["maxProperties"] as? Number)?.toLong()
        if (maxProperties != null && value.size > maxProperties) {
            throw JsonSchemaValidationException(path, "object has more than $maxProperties properties")
        }

        for ((key, item) in value) {
            val keyString = key as? String
                ?: throw JsonSchemaValidationException(path, "object keys must be strings")
            val propertySchema = properties[keyString]
            if (propertySchema is Map<*, *>) {
                @Suppress("UNCHECKED_CAST")
                validate(propertySchema as Map<String, Any?>, item, child(path, keyString))
            } else if (!properties.containsKey(keyString)) {
                when (val additional = schema["additionalProperties"]) {
                    false -> throw JsonSchemaValidationException(
                        child(path, keyString),
                        "additional property is not allowed"
                    )
                    is Map<*, *> -> {
                        @Suppress("UNCHECKED_CAST")
                        validate(additional as Map<String, Any?>, item, child(path, keyString))
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun validateArray(schema: Map<String, Any?>, value: List<*>, path: String) {
        val minItems = (schema["minItems"] as? Number)?.toLong()
        if (minItems != null && value.size < minItems) {
            throw JsonSchemaValidationException(path, "array has fewer than $minItems items")
        }
        val maxItems = (schema["maxItems"] as? Number)?.toLong()
        if (maxItems != null && value.size > maxItems) {
            throw JsonSchemaValidationException(path, "array has more than $maxItems items")
        }

        when (val items = schema["items"]) {
            is Map<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                val itemSchema = items as Map<String, Any?>
                value.forEachIndexed { index, item ->
                    validate(itemSchema, item, "$path[$index]")
                }
            }
            is List<*> -> {
                value.forEachIndexed { index, item ->
                    val itemSchema = items.getOrNull(index) as? Map<*, *> ?: return@forEachIndexed
                    @Suppress("UNCHECKED_CAST")
                    validate(itemSchema as Map<String, Any?>, item, "$path[$index]")
                }
            }
        }

        if (schema["uniqueItems"] == true) {
            for (i in value.indices) {
                for (j in 0 until i) {
                    if (jsonEquals(value[i], value[j])) {
                        throw JsonSchemaValidationException("$path[$i]", "array items must be unique")
                    }
                }
            }
        }
    }

    private fun validateString(schema: Map<String, Any?>, value: String, path: String) {
        val length = value.codePointCount(0, value.length)
        val minLength = (schema["minLength"] as? Number)?.toLong()
        if (minLength != null && length < minLength) {
            throw JsonSchemaValidationException(path, "string is shorter than $minLength characters")
        }
        val maxLength = (schema["maxLength"] as? Number)?.toLong()
        if (maxLength != null && length > maxLength) {
            throw JsonSchemaValidationException(path, "string is longer than $maxLength characters")
        }
        val pattern = schema["pattern"] as? String
        if (pattern != null && !Regex(pattern).containsMatchIn(value)) {
            throw JsonSchemaValidationException(path, "string does not match the required pattern")
        }
    }

    private fun validateNumber(schema: Map<String, Any?>, value: Number, path: String) {
        val number = value.toBigDecimal()

        (schema["minimum"] as? Number)?.let { minimum ->
            if (number < minimum.toBigDecimal()) {
                throw JsonSchemaValidationException(path, "number is less than the minimum $minimum")
            }
        }
        (schema["maximum"] as? Number)?.let { maximum ->
            if (number > maximum.toBigDecimal()) {
                throw JsonSchemaValidationException(path, "number is greater than the maximum $maximum")
            }
        }

        // 兼容 draft-04 的 boolean 形式与新版数字形式。
        when (val exclusiveMinimum = schema["exclusiveMinimum"]) {
            is Boolean -> {
                val minimum = schema["minimum"] as? Number
                if (exclusiveMinimum && minimum != null && number <= minimum.toBigDecimal()) {
                    throw JsonSchemaValidationException(path, "number must be greater than $minimum")
                }
            }
            is Number -> if (number <= exclusiveMinimum.toBigDecimal()) {
                throw JsonSchemaValidationException(
                    path,
                    "number must be greater than $exclusiveMinimum"
                )
            }
        }
        when (val exclusiveMaximum = schema["exclusiveMaximum"]) {
            is Boolean -> {
                val maximum = schema["maximum"] as? Number
                if (exclusiveMaximum && maximum != null && number >= maximum.toBigDecimal()) {
                    throw JsonSchemaValidationException(path, "number must be less than $maximum")
                }
            }
            is Number -> if (number >= exclusiveMaximum.toBigDecimal()) {
                throw JsonSchemaValidationException(
                    path,
                    "number must be less than $exclusiveMaximum"
                )
            }
        }

        val multipleOf = schema["multipleOf"] as? Number
        if (multipleOf != null) {
            val divisor = multipleOf.toBigDecimal()
            if (divisor.signum() > 0 && number.remainder(divisor).compareTo(BigDecimal.ZERO) != 0) {
                throw JsonSchemaValidationException(path, "number is not a multiple of $divisor")
            }
        }
    }

    private fun child(path: String, key: String): String = "$path.$key"

    private fun Number.toBigDecimal(): BigDecimal = when (this) {
        is BigDecimal -> this
        is BigInteger -> toBigDecimal()
        is Byte, is Short, is Int, is Long -> BigDecimal.valueOf(toLong())
        is Float -> if (isFinite()) BigDecimal(toDouble()) else BigDecimal.ZERO
        is Double -> if (isFinite()) BigDecimal.valueOf(this) else BigDecimal.ZERO
        else -> BigDecimal.valueOf(toDouble())
    }

    private fun jsonEquals(a: Any?, b: Any?): Boolean = when {
        a is Number && b is Number -> a.toBigDecimal().compareTo(b.toBigDecimal()) == 0
        a is Map<*, *> && b is Map<*, *> ->
            a.keys == b.keys && a.all { (key, value) -> jsonEquals(value, b[key]) }
        a is List<*> && b is List<*> ->
            a.size == b.size && a.indices.all { jsonEquals(a[it], b[it]) }
        else -> a == b
    }
}
