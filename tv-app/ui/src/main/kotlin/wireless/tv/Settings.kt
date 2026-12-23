package wireless.tv

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import wireless.control.PairedPc
import wireless.control.PairedStore
import wireless.usb.EnabledStore
import wireless.usb.NameStore
import wireless.usb.RumbleStore
import java.util.UUID

/** A damaged file would otherwise crash the app at every start: pairing again is the smaller harm. */
internal val startEmpty = ReplaceFileCorruptionHandler { emptyPreferences() }

private val Context.dataStore by preferencesDataStore("settings", corruptionHandler = startEmpty)

/** One "key<TAB>title" line per device that is switched on. */
private val DEVICES = stringSetPreferencesKey("devices")
/** One "vendor:serial<TAB>name" line per renamed device, the one set longest ago first. */
private val NAMES = stringPreferencesKey("names")
/** `vendor:serial` of each controller with vibration switched off. */
private val RUMBLE_OFF = stringSetPreferencesKey("rumble_off")
private val TV_ID = stringPreferencesKey("tv_id")
private val PC_ID = stringPreferencesKey("pc_id")
private val PC_NAME = stringPreferencesKey("pc_name")
private val PC_CERT = stringPreferencesKey("pc_cert_sha256")
private val PC_PAIRED_AT = stringPreferencesKey("pc_paired_at")

/** Typed by hand in early versions; pairing replaced it. */
private val OLD_ADDRESS = stringPreferencesKey("pc_address")

class Settings(private val context: Context) : EnabledStore, NameStore, RumbleStore, PairedStore {
    private fun read(): Preferences = runBlocking { context.dataStore.data.first() }

    private fun write(change: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        runBlocking { context.dataStore.edit { change(it) } }
    }

    /** Made once, on first use. */
    fun tvId(): String {
        read()[TV_ID]?.let { return it }
        val id = UUID.randomUUID().toString()
        write {
            it[TV_ID] = id
            it.remove(OLD_ADDRESS)
        }
        return id
    }

    private var pairedRead = false
    private var pairedPc: PairedPc? = null

    /** Kept after the first read, because the screen asks on every refresh. Only one instance writes it. */
    override var paired: PairedPc?
        @Synchronized get() {
            if (!pairedRead) {
                pairedPc = read().let { p ->
                    p[PC_CERT]?.let {
                        PairedPc(p[PC_ID].orEmpty(), p[PC_NAME].orEmpty(), it, p[PC_PAIRED_AT]?.toLongOrNull() ?: 0)
                    }
                }
                pairedRead = true
            }
            return pairedPc
        }
        @Synchronized set(value) {
            write { p ->
                if (value == null) {
                    listOf(PC_ID, PC_NAME, PC_CERT, PC_PAIRED_AT).forEach { p.remove(it) }
                } else {
                    p[PC_ID] = value.id
                    p[PC_NAME] = value.name
                    p[PC_CERT] = value.fingerprint
                    p[PC_PAIRED_AT] = value.pairedAt.toString()
                }
            }
            pairedPc = value
            pairedRead = true
        }

    override fun load(): Map<String, String> =
        read()[DEVICES].orEmpty().associate { it.substringBefore('\t') to it.substringAfter('\t') }

    override fun save(devices: Map<String, String>) = write { p ->
        p[DEVICES] = devices.map { "${it.key}\t${it.value}" }.toSet()
    }

    override fun loadRumbleOff(): Set<String> = read()[RUMBLE_OFF].orEmpty()

    override fun saveRumbleOff(ids: Set<String>) = write { p -> p[RUMBLE_OFF] = ids }

    /** Cleaned names hold no tab or line break, and the keys no control character. */
    override fun loadNames(): Map<String, String> =
        read()[NAMES].orEmpty().lines().filter { '\t' in it }
            .associate { it.substringBefore('\t') to it.substringAfter('\t') }

    override fun saveNames(names: Map<String, String>) = write { p ->
        p[NAMES] = names.entries.joinToString("\n") { "${it.key}\t${it.value}" }
    }
}
