package nz.eloque.foss_wallet.model.field

import android.icu.util.ULocale
import android.text.format.DateUtils
import nz.eloque.foss_wallet.parsing.TimeParser
import nz.eloque.foss_wallet.utils.inIgnoreCase
import java.text.NumberFormat
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

sealed class PassContent {
    data class Plain(
        val text: String,
    ) : PassContent() {
        override fun contains(query: String) = query inIgnoreCase text

        override fun prettyPrint(): String = text

        override fun isEmpty(): Boolean = text.isEmpty()
    }

    data class Currency(
        val amount: String,
        val currency: String,
    ) : PassContent() {
        override fun contains(query: String) = query inIgnoreCase amount || query inIgnoreCase currency

        override fun prettyPrint(): String = format(Locale.getDefault())

        override fun isEmpty(): Boolean = amount.isEmpty()

        fun format(locale: Locale): String {
            val number = amount.trim().toBigDecimalOrNull() ?: return "$amount $currency"
            val currencyFormat = NumberFormat.getCurrencyInstance(locale)
            return try {
                currencyFormat.currency = java.util.Currency.getInstance(currency)
                currencyFormat.format(number)
            } catch (_: IllegalArgumentException) {
                "${NumberFormat.getNumberInstance(locale).format(number)} $currency"
            }
        }
    }

    data class Numeric(
        val value: String,
        val style: NumberStyle,
    ) : PassContent() {
        override fun contains(query: String) = query inIgnoreCase value || query inIgnoreCase prettyPrint()

        override fun prettyPrint(): String = format(ULocale.getDefault())

        override fun isEmpty(): Boolean = value.isEmpty()

        fun format(locale: ULocale): String = value.toBigDecimalOrNull()?.let { style.format(it, locale) } ?: value
    }

    sealed class Temporal(
        private val value: PassDateTime,
    ) : PassContent() {
        abstract val isRelative: Boolean

        protected abstract fun formatter(): DateTimeFormatter

        override fun contains(query: String) = query inIgnoreCase prettyPrint()

        override fun prettyPrint(): String {
            val zone = ZoneId.systemDefault()
            return if (isRelative) {
                DateUtils.getRelativeTimeSpanString(value.toInstant(zone).toEpochMilli()).toString()
            } else {
                value.zonedAt(zone).format(formatter())
            }
        }

        override fun isEmpty(): Boolean = false
    }

    data class Date(
        val date: PassDateTime,
        val format: FormatStyle,
        override val isRelative: Boolean,
    ) : Temporal(date) {
        override fun formatter(): DateTimeFormatter = DateTimeFormatter.ofLocalizedDate(format)
    }

    data class Time(
        val time: PassDateTime,
        val format: FormatStyle,
        override val isRelative: Boolean,
    ) : Temporal(time) {
        override fun formatter(): DateTimeFormatter = DateTimeFormatter.ofLocalizedTime(format)
    }

    data class DateTime(
        val dateTime: PassDateTime,
        val dateStyle: FormatStyle,
        val timeStyle: FormatStyle,
        override val isRelative: Boolean,
    ) : Temporal(dateTime) {
        override fun formatter(): DateTimeFormatter = DateTimeFormatter.ofLocalizedDateTime(dateStyle, timeStyle)
    }

    companion object {
        const val PLAIN = 0
        const val CURRENCY = 1
        const val DATE = 2
        const val TIME = 3
        const val DATE_TIME = 4
        const val NUMERIC = 5

        fun deserialize(content: String): PassContent {
            if (content.length < 2 || !content[0].isDigit() || content[1] != '|') {
                return Plain(content)
            }
            val id = content[0].digitToInt()
            val body = content.substring(2)
            val components = body.split("|")
            return when (id) {
                CURRENCY -> Currency(components[0], components.getOrElse(1) { "" })
                DATE, TIME, DATE_TIME -> components.toTemporal(id) ?: Plain(body)
                NUMERIC -> components.toNumeric() ?: Plain(body)
                else -> Plain(body)
            }
        }

        private fun List<String>.toTemporal(id: Int): PassContent? {
            val date = getOrNull(0)?.let { TimeParser.parseOrNull(it) } ?: return null
            val format = getOrNull(1)?.toFormatStyleOrNull() ?: FormatStyle.MEDIUM
            val isRelative = getOrNull(2)?.toBoolean() ?: false
            return when (id) {
                DATE -> Date(date, format, isRelative)
                TIME -> Time(date, format, isRelative)
                // Values stored without a time style use the date style for both.
                else -> DateTime(date, format, getOrNull(3)?.toFormatStyleOrNull() ?: format, isRelative)
            }
        }

        private fun List<String>.toNumeric(): Numeric? {
            val value = getOrNull(0) ?: return null
            val style = getOrNull(1)?.let { name -> NumberStyle.entries.firstOrNull { it.name == name } } ?: return null
            return Numeric(value, style)
        }

        private fun String.toFormatStyleOrNull(): FormatStyle? =
            try {
                FormatStyle.valueOf(this)
            } catch (_: IllegalArgumentException) {
                null
            }
    }

    fun serialize(): String =
        when (this) {
            is Plain -> "$PLAIN|$text"
            is Currency -> "$CURRENCY|$amount|$currency"
            is Numeric -> "$NUMERIC|$value|${style.name}"
            is Date -> temporal(DATE, date, format, isRelative)
            is Time -> temporal(TIME, time, format, isRelative)
            is DateTime -> "${temporal(DATE_TIME, dateTime, dateStyle, isRelative)}|${timeStyle.name}"
        }

    private fun temporal(
        id: Int,
        value: PassDateTime,
        format: FormatStyle,
        isRelative: Boolean,
    ): String = "$id|${value.serialize()}|${format.name}|$isRelative"

    abstract fun contains(query: String): Boolean

    abstract fun prettyPrint(): String

    abstract fun isEmpty(): Boolean

    fun isNotEmpty() = !isEmpty()
}
