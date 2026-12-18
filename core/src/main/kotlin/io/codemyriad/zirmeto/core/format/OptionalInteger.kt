package io.codemyriad.zirmeto.core.format

import org.json.JSONObject
import java.math.BigDecimal

const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L

/** D127 requires the integer token 1. Never coerce strings, fractions or future schema revisions. */
internal fun JSONObject.isLibrarySchemaOne() = when (opt("schema")) {
    1, 1L -> true
    else -> false
}

/** Optional JSON integer, without org.json's string coercion, fractional truncation or Int overflow. */
fun JSONObject.optionalInteger(key: String, maximum: Long = MAX_SAFE_INTEGER): Long? {
    return try {
        (opt(key) as? Number)?.let { BigDecimal(it.toString()).longValueExact() }?.takeIf { it in 0..maximum }
    } catch (_: ArithmeticException) {
        null
    } catch (_: NumberFormatException) {
        null
    }
}
