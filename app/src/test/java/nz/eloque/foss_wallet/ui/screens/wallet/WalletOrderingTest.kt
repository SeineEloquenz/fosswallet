package nz.eloque.foss_wallet.ui.screens.wallet

import nz.eloque.foss_wallet.model.LocalizedPassWithTags
import nz.eloque.foss_wallet.model.PassRelevantDate
import nz.eloque.foss_wallet.model.SortOption
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZonedDateTime

class WalletOrderingTest {
    private fun pass(
        id: String,
        date: String,
        groupId: Long? = null,
    ): LocalizedPassWithTags =
        LocalizedPassWithTags.placeholder().let { placeholder ->
            placeholder.copy(
                pass =
                    placeholder.pass.copy(
                        id = id,
                        relevantDates = listOf(PassRelevantDate.Date(ZonedDateTime.parse(date))),
                    ),
                metadata = placeholder.metadata.copy(passId = id, groupId = groupId),
            )
        }

    private fun GroupedPasses.ids() = map { (groupId, passes) -> groupId to passes.map { it.pass.id } }

    @Test
    fun `earliest date emits each group at its first member and singles as individual rows`() {
        val passes =
            listOf(
                pass("single-24", "2025-12-24T10:00:00Z"),
                pass("group-26", "2025-12-26T10:00:00Z", groupId = 7),
                pass("group-28", "2025-12-28T10:00:00Z", groupId = 7),
                pass("single-30", "2025-12-30T10:00:00Z"),
            ).sortedWith(SortOption.RelevantDateEarliest.comparator)

        assertEquals(
            listOf(
                null to listOf("single-24"),
                7L to listOf("group-26", "group-28"),
                null to listOf("single-30"),
            ),
            orderedPassRows(passes, SortOption.RelevantDateEarliest).ids(),
        )
    }

    @Test
    fun `other sort modes keep group rows before individual single rows`() {
        val passes =
            listOf(
                pass("single-24", "2025-12-24T10:00:00Z"),
                pass("group-26", "2025-12-26T10:00:00Z", groupId = 7),
                pass("group-28", "2025-12-28T10:00:00Z", groupId = 7),
                pass("single-30", "2025-12-30T10:00:00Z"),
            )

        listOf(SortOption.TimeAdded, SortOption.RelevantDateLatest).forEach { sortOption ->
            assertEquals(
                sortOption.name,
                listOf(
                    7L to listOf("group-26", "group-28"),
                    null to listOf("single-24"),
                    null to listOf("single-30"),
                ),
                orderedPassRows(passes, sortOption).ids(),
            )
        }
    }
}
