package wireless.tv

import android.app.Application
import android.content.Intent
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import wireless.control.PairedPc
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsTest {
    @Test
    fun `the paired PC is read once and follows its own writes`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val settings = Settings(context)
        val pc = PairedPc("pc", "PC", "00", 1)
        settings.paired = pc
        assertEquals(pc, settings.paired)
        assertEquals(pc, Settings(context).paired, "stored")
        Settings(context).paired = null
        assertEquals(pc, settings.paired, "not read again")
        settings.paired = null
        assertEquals(null, settings.paired)
    }

    @Test
    fun `a damaged settings file starts empty`() {
        val file = File.createTempFile("damaged", ".preferences_pb")
        file.writeBytes(byteArrayOf(-1, -1, -1, -1, 7))
        val store = PreferenceDataStoreFactory.create(corruptionHandler = startEmpty) { file }
        assertEquals(emptyMap(), runBlocking { store.data.first() }.asMap())
    }

    @Test
    fun `sharing starts again after an update of the app, if a PC is paired`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val replaced = Intent(Intent.ACTION_MY_PACKAGE_REPLACED)
        Settings(app).paired = null
        BootReceiver().onReceive(app, replaced)
        assertNull(shadowOf(app).nextStartedService)
        Settings(app).paired = PairedPc("pc", "PC", "00", 1)
        BootReceiver().onReceive(app, replaced)
        assertEquals(ShareService::class.java.name, shadowOf(app).nextStartedService.component?.className)
        Settings(app).paired = null
    }

    @Test
    fun `names keep their order and survive forgetting the PC`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val settings = Settings(context)
        assertEquals(emptyMap(), settings.loadNames())
        settings.save(mapOf("2dc8:310a:B2" to "Pad"))
        settings.paired = PairedPc("pc", "PC", "00", 1)
        val names = linkedMapOf("2dc8:B2" to "Zed pad", "2dc8:A:1" to "Żółw")
        settings.saveNames(names)
        settings.paired = null
        assertEquals(names.entries.toList(), Settings(context).loadNames().entries.toList())
        assertEquals(mapOf("2dc8:310a:B2" to "Pad"), Settings(context).load())
    }
}
