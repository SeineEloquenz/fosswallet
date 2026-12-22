package nz.eloque.foss_wallet.parsing

import nz.eloque.foss_wallet.model.field.NumberStyle
import nz.eloque.foss_wallet.model.field.PassContent
import nz.eloque.foss_wallet.model.field.PassDateTime.Companion.ignoringTimeZone
import nz.eloque.foss_wallet.model.field.PassField
import nz.eloque.foss_wallet.model.field.PassField.Companion.dataDetectorTypesOrNull
import nz.eloque.foss_wallet.model.field.PassField.Companion.rowOrNull
import nz.eloque.foss_wallet.model.field.PassField.Companion.textAlignmentOrNull
import nz.eloque.foss_wallet.utils.stringOrNull
import org.json.JSONObject
import java.time.format.FormatStyle

object FieldParser {
    fun parse(field: JSONObject): PassField {
        val key = field.getString("key")
        val label = field.stringOrNull("label")
        val value =
            if (field.has("attributedValue")) {
                field.getString("attributedValue")
            } else if (field.has("value")) {
                field.getString("value")
            } else {
                "-"
            }
        val changeMessage = if (field.has("changeMessage")) field.getString("changeMessage") else null

        val numberStyle = field.stringOrNull("numberStyle")?.let { NumberStyle.fromJson(it) }

        val content =
            when {
                field.has("currencyCode") -> PassContent.Currency(value, field.getString("currencyCode"))
                numberStyle != null && value.toBigDecimalOrNull() != null -> PassContent.Numeric(value, numberStyle)
                else -> field.temporalOrNull(value) ?: PassContent.Plain(value)
            }

        return PassField(
            key,
            label,
            content,
            changeMessage,
            field.textAlignmentOrNull(),
            field.dataDetectorTypesOrNull(),
            field.rowOrNull(),
        )
    }

    private fun JSONObject.temporalOrNull(value: String): PassContent.Temporal? {
        val dateStyle = styleOrNull("dateStyle")
        val timeStyle = styleOrNull("timeStyle")
        val parsed = TimeParser.parseOrNull(value) ?: return null
        val dateTime = if (optBoolean("ignoresTimeZone")) parsed.ignoringTimeZone() else parsed
        val isRelative = optBoolean("isRelative")

        return when {
            dateStyle != null && timeStyle != null -> PassContent.DateTime(dateTime, dateStyle, timeStyle, isRelative)
            dateStyle != null -> PassContent.Date(dateTime, dateStyle, isRelative)
            timeStyle != null -> PassContent.Time(dateTime, timeStyle, isRelative)
            else -> null
        }
    }

    private fun JSONObject.styleOrNull(key: String): FormatStyle? =
        when (stringOrNull(key)) {
            null, "PKDateStyleNone" -> null
            "PKDateStyleShort" -> FormatStyle.SHORT
            "PKDateStyleLong" -> FormatStyle.LONG
            "PKDateStyleFull" -> FormatStyle.FULL
            else -> FormatStyle.MEDIUM
        }
}
