package nz.eloque.foss_wallet.persistence

import android.content.SharedPreferences
import androidx.annotation.StringRes
import androidx.compose.ui.Alignment
import androidx.core.content.edit
import jakarta.inject.Inject
import nz.eloque.foss_wallet.R
import nz.eloque.foss_wallet.model.SortOption
import nz.eloque.foss_wallet.model.SortOptionSerializer
import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlin.time.toDuration

internal const val MIN_SYNC_INTERVAL_MINUTES = 15L

private const val SYNC_INTERVAL = "syncInterval"
private const val SYNC_ENABLED = "syncEnabled"
private const val BARCODE_POSITION = "barcodePosition"
private const val PASS_VIEW_BRIGHTNESS = "passViewBrightness"
private const val FULLSCREEN_ONLY_BRIGHTNESS = "fullscreenOnlyBrightness"
private const val SORT_OPTION = "walletViewSortOption"
private const val DELETE_CONFIRMATION_ENABLED = "deleteConfirmationEnabled"
private const val BACKFILLED_PARSER_VERSION = "backfilledParserVersion"
private const val SCHEDULING_VERSION = "schedulingVersion"

sealed class BarcodePosition(
    val alignment: Alignment,
    val key: String,
    @param:StringRes val label: Int,
) {
    object Top : BarcodePosition(Alignment.TopCenter, "TOP", R.string.barcode_position_top)

    object Center : BarcodePosition(Alignment.Center, "CENTER", R.string.barcode_position_center)

    object Bottom : BarcodePosition(Alignment.BottomCenter, "BOTTOM", R.string.barcode_position_bottom)

    companion object {
        fun all(): List<BarcodePosition> = listOf(Top, Center, Bottom)

        fun of(representation: String): BarcodePosition =
            when (representation) {
                Top.key -> Top
                Center.key -> Center
                Bottom.key -> Bottom
                else -> Center
            }
    }
}

class SettingsStore
    @Inject
    constructor(
        private val prefs: SharedPreferences,
    ) {
        fun isSyncEnabled(): Boolean = prefs.getBoolean(SYNC_ENABLED, false)

        fun backfilledParserVersion(): Int = prefs.getInt(BACKFILLED_PARSER_VERSION, 0)

        fun setBackfilledParserVersion(version: Int) = prefs.edit { putInt(BACKFILLED_PARSER_VERSION, version) }

        fun schedulingVersion(): Int = prefs.getInt(SCHEDULING_VERSION, 0)

        fun setSchedulingVersion(version: Int) = prefs.edit { putInt(SCHEDULING_VERSION, version) }

        fun enableSync(enabled: Boolean) = prefs.edit { putBoolean(SYNC_ENABLED, enabled) }

        fun increasePassViewBrightness(): Boolean = prefs.getBoolean(PASS_VIEW_BRIGHTNESS, false)

        fun enablePassViewBrightness(enabled: Boolean) = prefs.edit { putBoolean(PASS_VIEW_BRIGHTNESS, enabled) }

        fun fullscreenOnlyBrightness(): Boolean = prefs.getBoolean(FULLSCREEN_ONLY_BRIGHTNESS, false)

        fun setFullscreenOnlyBrightness(enabled: Boolean) = prefs.edit { putBoolean(FULLSCREEN_ONLY_BRIGHTNESS, enabled) }

        fun syncInterval(): Duration {
            val amount = prefs.getLong(SYNC_INTERVAL, 60)
            return amount.coerceAtLeast(MIN_SYNC_INTERVAL_MINUTES).toDuration(DurationUnit.MINUTES)
        }

        fun setSyncInterval(duration: Duration) =
            prefs.edit {
                putLong(SYNC_INTERVAL, duration.inWholeMinutes.coerceAtLeast(MIN_SYNC_INTERVAL_MINUTES))
            }

        fun barcodePosition(): BarcodePosition = BarcodePosition.of(prefs.getString(BARCODE_POSITION, BarcodePosition.Center.key)!!)

        fun setBarcodePosition(barcodePosition: BarcodePosition) = prefs.edit { putString(BARCODE_POSITION, barcodePosition.key) }

        fun sortOption(): SortOption = SortOptionSerializer.deserialize(prefs.getString(SORT_OPTION, "")!!) ?: SortOption.TimeAdded

        fun setSortOption(sortOption: SortOption) = prefs.edit { putString(SORT_OPTION, SortOptionSerializer.serialize(sortOption)) }

        fun deleteConfirmationEnabled(): Boolean = prefs.getBoolean(DELETE_CONFIRMATION_ENABLED, true)

        fun setDeleteConfirmationEnabled(enabled: Boolean) = prefs.edit { putBoolean(DELETE_CONFIRMATION_ENABLED, enabled) }
    }
