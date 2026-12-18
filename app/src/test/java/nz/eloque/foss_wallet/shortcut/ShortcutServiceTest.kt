package nz.eloque.foss_wallet.shortcut

import androidx.test.core.app.ApplicationProvider
import nz.eloque.foss_wallet.model.Pass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShortcutServiceTest {
    private val service = ShortcutService(ApplicationProvider.getApplicationContext())

    @Test
    fun `disable shortcut with empty message does not throw`() {
        val pass = Pass.placeholder()
        service.disable(pass)
    }

    @Test
    fun `create shortcut with blank description falls back without throwing`() {
        val pass = Pass.placeholder()
        service.create(pass, "")
    }
}
