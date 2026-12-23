package wireless.usb

import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * The log file. Callers pass events only: never USB data, and keys only through [redact].
 * When full, the file moves to "<name>.1" and a new one starts.
 */
class EventLog(
    private val file: File,
    private val maxBytes: Long = 256 * 1024,
    private val echo: (String) -> Unit = {},
) {
    private val format = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")

    /** The last lines for the screen, newest first, without anything that identifies hardware. */
    @Synchronized
    fun recent(count: Int = 200): List<String> {
        fun read(f: File) = runCatching { f.readLines() }.getOrDefault(emptyList())
        val now = read(file)
        val before = if (now.size < count) read(File(file.path + ".1")) else emptyList()
        return (before + now).takeLast(count).asReversed().map(::forScreen)
    }

    @Synchronized
    fun add(message: String) {
        echo(message)
        runCatching {
            if (file.length() > maxBytes) {
                val old = File(file.path + ".1")
                old.delete()
                file.renameTo(old)
            }
            file.appendText("${LocalDateTime.now().format(format)} $message\n")
        }
    }
}

private val SERIAL = Regex("""\b([0-9a-f]{4}:[0-9a-f]{4}):(…[^ ]{1,2}|\?|-)""")
private val IPV4 = Regex("""\b\d{1,3}(\.\d{1,3}){3}\b""")
private val IPV6 = Regex("""(?<![\w:])([0-9a-fA-F]{0,4}:){3,7}[0-9a-fA-F]{0,4}(%\w+)?""")
private val LONG_HEX = Regex("""\b[0-9a-fA-F]{16,}\b""")
private val MILLIS = Regex("""^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d)\.\d{3}""")

/** No serial numbers, long identifiers or addresses, except the one of the paired PC. */
internal fun forScreen(line: String): String {
    var text = line.replace(MILLIS, "$1").replace(SERIAL, "$1").replace(LONG_HEX, "…")
    // Only the paired PC gets this far, so its address may stay.
    if ("control: PC connected from " !in text) text = text.replace(IPV4, "…").replace(IPV6, "…")
    return text
}
