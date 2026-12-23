package wireless.usb

import java.util.concurrent.Executor

/** A plugged-in device as Android describes it. `name` changes on every replug. */
data class UsbDesc(
    val name: String,
    val vendorId: Int,
    val productId: Int,
    val title: String,
    /** Why it cannot be shared, or null. */
    val unsupported: String? = null,
    /** See [kindOf]. */
    val kind: String = "other",
)

interface ClaimedDevice {
    val info: DeviceInfo
    val endpoints: Set<Int>
    fun newEngine(): ClosableEngine
    fun close()
}

interface ClosableEngine : UsbEngine, AutoCloseable {
    /** True after `close` if requests could not be collected. The claimed device must not be reused. */
    val leaked: Boolean get() = false

    override fun close()
}

interface UsbHost {
    /** False once the device has been unplugged. */
    fun isPresent(name: String): Boolean

    fun hasPermission(name: String): Boolean
    fun requestPermission(name: String)

    /** True if Android itself shows the permission prompt when this device is plugged in. */
    fun systemAsksOnAttach(vendorId: Int, productId: Int): Boolean

    /** Needs permission. Null if unknown to the app or without a serial number. */
    fun serial(name: String): String?

    /** Opens the device and claims its interfaces. Null on failure. */
    fun claim(name: String): ClaimedDevice?
}

/** Keys of devices whose switch is on, with the title to show while they are away. */
interface EnabledStore {
    fun load(): Map<String, String>
    fun save(devices: Map<String, String>)
}

/** The names the user typed, by `vendor:serial`, the one set longest ago first. */
interface NameStore {
    fun loadNames(): Map<String, String>

    /** Throws if the names could not be saved. */
    fun saveNames(names: Map<String, String>)
}

/** The controllers whose vibration the user switched off, by `vendor:serial`. */
interface RumbleStore {
    fun loadRumbleOff(): Set<String>

    /** Throws if it could not be saved. */
    fun saveRumbleOff(ids: Set<String>)
}

private object NoRumbleStore : RumbleStore {
    override fun loadRumbleOff() = emptySet<String>()
    override fun saveRumbleOff(ids: Set<String>) = Unit
}

private object NoNameStore : NameStore {
    override fun loadNames() = emptyMap<String, String>()
    override fun saveNames(names: Map<String, String>) = Unit
}

private const val MAX_NAMES = 100
private const val MAX_NAME_LENGTH = 40

private val HIDDEN_CHARACTERS = listOf(
    Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED,
).map { it.toInt() }.toSet()

/** A typed name made safe to show (protocol.md section 3). Empty means no name. */
fun cleanName(name: String): String {
    val spaced = StringBuilder()
    var space = false
    var at = 0
    while (at < name.length) {
        val point = name.codePointAt(at)
        at += Character.charCount(point)
        if (Character.isWhitespace(point) || Character.isSpaceChar(point) || point == 0x85) {
            if (!space) spaced.append(' ')
            space = true
        } else {
            space = false
            spaced.appendCodePoint(point)
        }
    }
    val shown = StringBuilder()
    at = 0
    while (at < spaced.length) {
        val point = spaced.codePointAt(at)
        at += Character.charCount(point)
        if (Character.getType(point) !in HIDDEN_CHARACTERS) shown.appendCodePoint(point)
    }
    val trimmed = shown.toString().trim()
    val length = minOf(trimmed.codePointCount(0, trimmed.length), MAX_NAME_LENGTH)
    return trimmed.substring(0, trimmed.offsetByCodePoints(0, length)).trim()
}

class DeviceRow(
    val id: String,
    val title: String,
    val detail: String,
    val state: String,
    val on: Boolean,
    val switchable: Boolean,
    /** A protocol state name, or "releasing", "away" or "controller_off". */
    val code: String,
    /** Why, for "error" and "unsupported". */
    val reason: String? = null,
    val kind: String = "other",
    /** The maker's name; `title` may be the user's. */
    val maker: String = title,
)

/** An open data session, returned to the listener. */
class OpenDevice(val device: ImportedDevice, val close: () -> Unit)

/** Product IDs a wireless receiver shows, with the name `IDLE`, while its controller is off or out of range. */
private val IDLE_IDS = setOf(0x2dc8 to 0x301c)
private const val IDLE_TITLE = "Wireless receiver"

fun redact(key: String): String {
    val serial = key.substringAfterLast(':')
    return if (serial == "-" || serial == "?") key else key.substringBeforeLast(':') + ":…" + serial.takeLast(2)
}

/** A plugged-in device as the control channel reports it (protocol.md section 3). */
data class DeviceView(
    val key: String,
    val busid: String,
    val name: String,
    val vid: String,
    val pid: String,
    val state: String,
    val reason: String?,
    val kind: String = "other",
    /** The maker's name; set only while the device can be renamed. */
    val originalName: String? = null,
    /** Whether vibration reaches the controller; null if it cannot be switched. */
    val rumble: Boolean? = null,
)

/** The answer to a rename request. */
sealed interface RenameAnswer {
    data class Device(val view: DeviceView) : RenameAnswer
    data object Unknown : RenameAnswer
    data object CannotRename : RenameAnswer
}

/** The answer to a switch request by key. */
sealed interface SwitchAnswer {
    data class Device(val view: DeviceView) : SwitchAnswer
    data object Unknown : SwitchAnswer
}

private val ATTACH_REASONS = setOf("refused", "timeout", "driver_missing", "driver_error", "network")

/** Owns device state (docs/design.md, "State flow"). All methods are safe to call from any thread. */
class DeviceManager(
    private val host: UsbHost,
    private val store: EnabledStore,
    private val log: (String) -> Unit = {},
    private val onChange: () -> Unit = {},
    /** Runs the blocking part of closing a device, one task at a time. */
    private val worker: Executor = Executor { it.run() },
    private val nameStore: NameStore = NoNameStore,
    private val rumbleStore: RumbleStore = NoRumbleStore,
) {
    private class Active(val engine: ClosableEngine, val drop: () -> Unit) {
        var closing = false
    }

    private class Entry(val desc: UsbDesc) {
        var state = initialState(desc.unsupported != null)
        var key = keyFor(desc, "?")
        var claimed: ClaimedDevice? = null
        var active: Active? = null

        /** True when the user flipped the switch for this very device. */
        var chosen = false

        /** Set at the first claim: its vibration message is known. */
        var rumbles = false

        /** Switched off, waiting for the PC to detach or for the device to close. */
        var releasing = false
        val afterRelease = mutableListOf<() -> Unit>()
    }

    /** Asks the PC to detach, and calls `done` once it has answered or given up. */
    @Volatile
    var detacher: (key: String, busid: String, done: () -> Unit) -> Unit = { _, _, done -> done() }

    private val entries = LinkedHashMap<String, Entry>()
    private val enabled = LinkedHashMap(store.load())
    private val names = LinkedHashMap(nameStore.loadNames())

    /** Replaced, never changed: open sessions read it without the lock. */
    @Volatile
    private var rumbleOff: Set<String> = rumbleStore.loadRumbleOff()

    val attached: Boolean @Synchronized get() = entries.values.any { it.active != null }

    @Synchronized
    fun plugged(desc: UsbDesc, atStart: Boolean = false) {
        // Android can hand over an old "attached" message for a device that has gone.
        if (desc.name in entries || !host.isPresent(desc.name)) return
        val entry = Entry(desc)
        entries[desc.name] = entry
        log("plugged ${entry.key} ${desc.name}")
        val model = modelOf(desc)
        val twins = entries.values.count { modelOf(it.desc) == model }
        // Two identical units: without a serial the stored switch cannot be matched, so do not guess.
        val stored = enabled.keys.filter { it.startsWith("$model:") }
        if (!isIdle(desc) && desc.unsupported == null && stored.isNotEmpty() && !(twins > 1 && stored.any { it.endsWith(":-") })) {
            val ask = atStart || !host.systemAsksOnAttach(desc.vendorId, desc.productId)
            turnOn(entry, ask)
        }
        onChange()
    }

    @Synchronized
    fun unplugged(name: String) {
        val entry = entries.remove(name) ?: return
        release(entry)
        apply(entry, DeviceEvent.Unplugged)
        onChange()
    }

    /** The switch on a row. `id` is a row id. */
    @Synchronized
    fun setEnabled(id: String, on: Boolean) {
        val entry = entries[id]
        if (entry == null) {
            // A row for a device that is away.
            if (!on && enabled.remove(id) != null) save()
        } else if (on) {
            switchOn(entry)
        } else {
            return switchOff(entry) {}
        }
        onChange()
    }

    /**
     * The PC's switch. `busid` picks the device and `key` must still be its key. `done` is called once,
     * under this manager's lock.
     */
    @Synchronized
    fun setDevice(key: String, busid: String, on: Boolean, done: (SwitchAnswer) -> Unit) {
        val entry = listed(busid)
        if (entry == null || entry.key != key) return done(SwitchAnswer.Unknown)
        // It may be unplugged before the answer is due.
        val answer = {
            done(if (entries[entry.desc.name] === entry) SwitchAnswer.Device(view(entry)) else SwitchAnswer.Unknown)
        }
        if (on) {
            switchOn(entry)
            onChange()
            answer()
        } else {
            switchOff(entry, answer)
        }
    }

    /**
     * The PC's rename. `name` null or empty goes back to the maker's name. `done` is called once, under
     * this manager's lock, before `onChange`, and state, claim and session stay as they are.
     */
    @Synchronized
    fun setName(key: String, busid: String, name: String?, done: (RenameAnswer) -> Unit) {
        val entry = listed(busid)
        if (entry == null || entry.key != key) return done(RenameAnswer.Unknown)
        val id = renameId(entry) ?: return done(RenameAnswer.CannotRename)
        val typed = cleanName(name.orEmpty())
        val next = LinkedHashMap(names)
        next.remove(id)
        if (typed.isNotEmpty() && typed != cleanName(entry.desc.title)) next[id] = typed
        while (next.size > MAX_NAMES) next.remove(next.keys.first())
        if (next.entries.toList() == names.entries.toList()) return done(RenameAnswer.Device(view(entry)))
        try {
            nameStore.saveNames(LinkedHashMap(next))
        } catch (e: Exception) {
            log("${redact(entry.key)} could not be renamed: ${e.javaClass.simpleName}")
            return done(RenameAnswer.CannotRename)
        }
        names.clear()
        names.putAll(next)
        log("renamed ${redact(entry.key)}")
        done(RenameAnswer.Device(view(entry)))
        onChange()
    }

    /** The PC's vibration switch. Answers and behaves like [setName]; an open session follows at once. */
    @Synchronized
    fun setRumble(key: String, busid: String, on: Boolean, done: (RenameAnswer) -> Unit) {
        val entry = listed(busid)
        if (entry == null || entry.key != key) return done(RenameAnswer.Unknown)
        val id = renameId(entry)?.takeIf { entry.rumbles } ?: return done(RenameAnswer.CannotRename)
        val next = LinkedHashSet(rumbleOff)
        if (on) next.remove(id) else next.add(id)
        while (next.size > MAX_NAMES) next.remove(next.first())
        if (next == rumbleOff) return done(RenameAnswer.Device(view(entry)))
        try {
            rumbleStore.saveRumbleOff(next)
        } catch (e: Exception) {
            log("${redact(entry.key)} rumble could not be saved: ${e.javaClass.simpleName}")
            return done(RenameAnswer.CannotRename)
        }
        rumbleOff = next
        // A vibration that is running now would otherwise go on until the game ends it.
        if (!on) (entry.active?.engine as? RumbleEngine)?.stop()
        log("rumble ${if (on) "on" else "off"} for ${redact(entry.key)}")
        done(RenameAnswer.Device(view(entry)))
        onChange()
    }

    /** The device the PC means by `busid`. */
    private fun listed(busid: String) = entries.values.firstOrNull { !isIdle(it.desc) && busidOf(it) == busid }

    private fun busidOf(entry: Entry): String {
        val (bus, dev) = entry.desc.name.split('/').takeLast(2).map(String::toInt)
        return "$bus-$dev"
    }

    /**
     * What a typed name is stored under, or null while this device cannot be renamed: its serial is
     * unknown or unusable, or a second unit with the same one is plugged in.
     */
    private fun renameId(entry: Entry): String? {
        if (isIdle(entry.desc)) return null
        val id = nameId(entry.key) ?: return null
        return id.takeIf { entries.values.count { !isIdle(it.desc) && nameId(it.key) == id } == 1 }
    }

    private fun switchOn(entry: Entry) {
        if (entry.releasing || isIdle(entry.desc) || entry.state == DeviceState.Unsupported) return
        entry.chosen = true
        if (entry.state is DeviceState.Error) {
            apply(entry, DeviceEvent.SwitchOff)
            // Still claimed when only the PC's attach failed.
            if (entry.claimed != null) return apply(entry, DeviceEvent.SwitchOn(true))
        }
        turnOn(entry, ask = true)
    }

    /** An attached PC detaches first; the device is released after that. */
    private fun switchOff(entry: Entry, after: () -> Unit) {
        entry.afterRelease += after
        if (entry.releasing) return
        forget(entry)
        entry.releasing = true
        val finish = {
            release(entry) {
                entry.releasing = false
                apply(entry, DeviceEvent.SwitchOff)
                onChange()
                val waiting = entry.afterRelease.toList()
                entry.afterRelease.clear()
                waiting.forEach { it() }
            }
        }
        onChange()
        val busid = entry.claimed?.info?.busid
        if (entry.active != null && busid != null) {
            detacher(entry.key, busid) { synchronized(this) { finish() } }
        } else {
            finish()
        }
    }

    /** What the PC reported after trying to attach. */
    @Synchronized
    fun attachResult(busid: String, ok: Boolean, reason: String?) {
        val entry = entries.values.firstOrNull { it.claimed?.info?.busid == busid } ?: return
        if (entry.releasing) return
        if (ok) {
            if (entry.active == null) return
            apply(entry, DeviceEvent.AttachOk)
        } else {
            apply(entry, DeviceEvent.Failed(reason?.takeIf { it in ATTACH_REASONS } ?: "driver_error"))
        }
        onChange()
    }

    /** Idle receivers are left out: there is nothing the PC could do with them. */
    @Synchronized
    fun snapshot(): List<DeviceView> = entries.values.filterNot { isIdle(it.desc) }.map(::view)

    /** Runs `block` with the current devices while no change can happen. */
    @Synchronized
    fun <T> read(block: (List<DeviceView>) -> T): T = block(snapshot())

    /** The one place that decides what a plugged-in device is called. */
    private fun shownName(entry: Entry) = renameId(entry)?.let(names::get) ?: entry.desc.title

    private fun view(entry: Entry): DeviceView {
        val state = entry.state
        return DeviceView(
            key = entry.key,
            busid = busidOf(entry),
            name = shownName(entry),
            vid = "%04x".format(entry.desc.vendorId),
            pid = "%04x".format(entry.desc.productId),
            state = if (state is DeviceState.Error) "error" else label(state),
            reason = (state as? DeviceState.Error)?.reason,
            kind = entry.desc.kind,
            originalName = entry.desc.title.takeIf { renameId(entry) != null },
            rumble = renameId(entry)?.takeIf { entry.rumbles }?.let { it !in rumbleOff },
        )
    }

    /** The user answered Android's prompt. */
    @Synchronized
    fun permission(name: String, granted: Boolean) {
        val entry = entries[name] ?: return
        if (entry.state != DeviceState.NeedsPermission) return
        if (granted) claim(entry) else apply(entry, DeviceEvent.PermissionDenied)
        onChange()
    }

    private fun turnOn(entry: Entry, ask: Boolean) {
        if (entry.releasing || entry.state != DeviceState.Available) return
        val permitted = host.hasPermission(entry.desc.name)
        apply(entry, DeviceEvent.SwitchOn(permitted))
        if (permitted) {
            claim(entry)
        } else if (ask) {
            host.requestPermission(entry.desc.name)
        }
    }

    private fun claim(entry: Entry) {
        val key = keyFor(entry.desc, host.serial(entry.desc.name) ?: "-")
        // Switched on automatically, but it turns out to be a different unit of the same model.
        if (!entry.chosen && key !in enabled) {
            apply(entry, DeviceEvent.SwitchOff)
            entry.key = key
            return
        }
        entry.key = key
        val claimed = host.claim(entry.desc.name)
        if (claimed == null) {
            apply(entry, DeviceEvent.Failed("claim_failed"))
        } else {
            entry.claimed = claimed
            entry.rumbles = canRumble(claimed.info)
            apply(entry, DeviceEvent.Claimed)
        }
        remember(entry)
    }

    private fun remember(entry: Entry) {
        if (enabled[entry.key] == entry.desc.title) return
        enabled[entry.key] = entry.desc.title
        save()
    }

    private fun forget(entry: Entry) {
        val model = modelOf(entry.desc)
        // Before permission the serial is unknown ("?", never stored).
        val changed = if (entry.key.endsWith(":?")) {
            // A twin that is plugged in and whose serial is known keeps its own switch.
            val others = entries.values.filter { it !== entry && !it.key.endsWith(":?") }.map { it.key }.toSet()
            enabled.keys.removeAll { it.startsWith("$model:") && it !in others }
        } else {
            enabled.remove(entry.key) != null
        }
        if (changed) save()
    }

    private fun save() = store.save(LinkedHashMap(enabled))

    /** Ends the session now; the slow closing happens on the worker, then `then` under the lock. */
    private fun release(entry: Entry, then: () -> Unit = {}) {
        val active = entry.active
        val claimed = entry.claimed
        entry.active = null
        entry.claimed = null
        active?.drop?.invoke()
        worker.execute {
            active?.engine?.close()
            claimed?.close()
            synchronized(this) { then() }
        }
    }

    private fun apply(entry: Entry, event: DeviceEvent) {
        val next = entry.state.on(event)
        if (next != entry.state) log("${redact(entry.key)} ${label(entry.state)} -> ${label(next)}")
        entry.state = next
    }

    @Synchronized
    fun exported(): List<DeviceInfo> = entries.values.mapNotNull { e ->
        e.claimed?.info.takeIf { !e.releasing && canServe(e.state) }
    }

    /** A claimed device in `error` is one the PC failed to attach; it may try again. */
    private fun canServe(state: DeviceState) =
        state == DeviceState.Enabled || state == DeviceState.Attached || state is DeviceState.Error

    /** Null unless the device is enabled and has no session. `drop` must close the connection. */
    @Synchronized
    fun open(busid: String, drop: () -> Unit): OpenDevice? {
        val entry = entries.values.firstOrNull { it.claimed?.info?.busid == busid } ?: return null
        val claimed = entry.claimed ?: return null
        if (entry.releasing || !canServe(entry.state) || entry.active != null) return null
        // Shown as attached only once the PC confirms it with attachResult.
        val id = nameId(entry.key)
        val engine = claimed.newEngine()
        val active = Active(if (entry.rumbles) RumbleEngine(engine) { id in rumbleOff } else engine, drop)
        entry.active = active
        onChange()
        return OpenDevice(ImportedDevice(claimed.info, claimed.endpoints, active.engine)) { closed(entry, active) }
    }

    @Synchronized
    private fun closed(entry: Entry, active: Active) {
        if (entry.active !== active || active.closing) return // already released
        active.closing = true
        worker.execute {
            active.engine.close()
            synchronized(this) { finishClosed(entry, active) }
        }
    }

    private fun finishClosed(entry: Entry, active: Active) {
        if (entry.active !== active) return // released meanwhile
        entry.active = null
        apply(entry, DeviceEvent.ConnectionLost)
        if (active.engine.leaked) {
            // Switching off and on claims the device afresh.
            entry.claimed?.close()
            entry.claimed = null
            apply(entry, DeviceEvent.Failed("usb_stuck"))
        }
        onChange()
    }

    @Synchronized
    fun rows(): List<DeviceRow> {
        val present = entries.values.toList()
        // Away unless it is plugged itself, or could be: a unit of its model whose serial is not known yet.
        val away = enabled.filterKeys { key ->
            present.none {
                !isIdle(it.desc) && (it.key == key || it.key.endsWith(":?") && key.startsWith(modelOf(it.desc) + ":"))
            }
        }
        val idleVendors = present.filter { isIdle(it.desc) }.map { it.desc.vendorId }.toSet()
        val awayVendors = away.keys.map { it.substringBefore(':').toInt(16) }.toSet()

        val rows = present.filterNot { isIdle(it.desc) && it.desc.vendorId in awayVendors }.map { e ->
            val idle = isIdle(e.desc)
            val on = !e.releasing && (e.state == DeviceState.NeedsPermission || canServe(e.state))
            DeviceRow(
                id = e.desc.name,
                // A receiver calls itself IDLE, which tells nobody anything.
                title = if (idle) IDLE_TITLE else shownName(e),
                detail = modelOf(e.desc) + (e.claimed?.let { " · bus ${it.info.busid}" } ?: ""),
                state = if (idle) "controller off" else describe(e),
                on = on,
                switchable = !idle && !e.releasing && e.state != DeviceState.Unsupported,
                code = when {
                    idle -> "controller_off"
                    e.releasing -> "releasing"
                    e.state is DeviceState.Error -> "error"
                    else -> label(e.state)
                },
                reason = (e.state as? DeviceState.Error)?.reason ?: e.desc.unsupported,
                kind = e.desc.kind,
                maker = if (idle) IDLE_TITLE else e.desc.title,
            )
        }
        return rows + away.map { (key, title) ->
            val vendor = key.substringBefore(':').toInt(16)
            DeviceRow(
                id = key,
                title = nameId(key)?.let(names::get) ?: title,
                detail = key.substringBeforeLast(':'),
                state = if (vendor in idleVendors) "controller off" else "not connected",
                on = true,
                switchable = true,
                code = if (vendor in idleVendors) "controller_off" else "away",
                kind = awayKind(vendor),
                maker = title,
            )
        }
    }

    @Synchronized
    fun shutdown() {
        entries.values.forEach(::release)
        entries.clear()
    }

    private fun describe(entry: Entry) = if (entry.releasing) "switching off" else when (val s = entry.state) {
        DeviceState.Available -> "off"
        DeviceState.NeedsPermission -> "waiting for OK on the TV (switch off and on to ask again)"
        DeviceState.Enabled -> "ready for the PC"
        DeviceState.Attached -> "in use by the PC"
        is DeviceState.Error -> "problem: " + s.reason.replace('_', ' ')
        DeviceState.Unsupported -> "not supported: " + entry.desc.unsupported
        DeviceState.Gone -> "not connected"
    }
}

/** State names as protocol messages use them. */
fun label(state: DeviceState) = when (state) {
    DeviceState.Available -> "available"
    DeviceState.NeedsPermission -> "needs_permission"
    DeviceState.Enabled -> "enabled"
    DeviceState.Attached -> "attached"
    is DeviceState.Error -> "error(${state.reason})"
    DeviceState.Unsupported -> "unsupported"
    DeviceState.Gone -> "gone"
}

private fun modelOf(desc: UsbDesc) = "%04x:%04x".format(desc.vendorId, desc.productId)
private fun keyFor(desc: UsbDesc, serial: String) = modelOf(desc) + ":" + serial
/** An awake controller can use the same ID as its sleeping receiver, so the name decides too. */
private fun isIdle(desc: UsbDesc) = desc.title == "IDLE" && desc.vendorId to desc.productId in IDLE_IDS

/** `vendor:serial` from a key, or null without a serial that can be stored. */
private fun nameId(key: String): String? {
    val parts = key.split(':', limit = 3)
    val serial = parts.getOrNull(2) ?: return null
    if (serial.isEmpty() || serial == "?" || serial == "-" || serial.any(Char::isISOControl)) return null
    return parts[0] + ":" + serial
}
