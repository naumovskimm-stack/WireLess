package wireless.control

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import wireless.usb.DeviceView

const val VERSION = 1
const val MAX_FRAME = 65536
const val MAX_UNPAIRED_FRAME = 4096

/** A message from the peer. Missing or wrongly typed fields read as null. */
class Message(private val json: JsonObject) {
    val type: String = string("type") ?: throw IOException("no type")

    private fun primitive(name: String) = json[name] as? JsonPrimitive

    fun string(name: String): String? = primitive(name)?.takeIf { it.isString }?.content
    /** True only for a field that is there and holds `null`. */
    fun isNull(name: String) = json[name] is JsonNull
    fun int(name: String): Int? = primitive(name)?.takeUnless { it.isString }?.intOrNull
    fun bool(name: String): Boolean? = primitive(name)?.takeUnless { it.isString }?.booleanOrNull
}

/** One frame: a 4-byte length and that much JSON. Throws on anything else. */
fun readMessage(input: DataInputStream, limit: Int): Message {
    val length = input.readInt()
    if (length < 1 || length > limit) throw IOException("bad frame length $length")
    val bytes = ByteArray(length)
    input.readFully(bytes)
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    val json = try {
        Json.parseToJsonElement(decoder.decode(ByteBuffer.wrap(bytes)).toString())
    } catch (e: IllegalArgumentException) {
        throw IOException("invalid JSON")
    }
    return Message(json as? JsonObject ?: throw IOException("not an object"))
}

private fun element(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is List<*> -> kotlinx.serialization.json.JsonArray(value.map(::element))
    else -> error("cannot encode $value")
}

/** The longest start of `text` that fits in `limit` bytes of UTF-8, never splitting a character. */
fun limitUtf8(text: String, limit: Int): String {
    var bytes = 0
    var end = 0
    while (end < text.length) {
        val point = text.codePointAt(end)
        bytes += when {
            point < 0x80 -> 1
            point < 0x800 -> 2
            point < 0x10000 -> 3
            else -> 4
        }
        if (bytes > limit) break
        end += Character.charCount(point)
    }
    return text.substring(0, end)
}

/** A framed message. */
fun frame(type: String, vararg fields: Pair<String, Any?>): ByteArray {
    val json = JsonObject(mapOf("type" to element(type)) + fields.associate { it.first to element(it.second) })
    val body = json.toString().toByteArray()
    check(body.size <= MAX_FRAME) { "message too large" }
    return ByteBuffer.allocate(4 + body.size).putInt(body.size).put(body).array()
}

fun deviceJson(device: DeviceView) = JsonObject(
    listOfNotNull(
        device.originalName?.let { "original_name" to element(it.take(100)) },
        device.rumble?.let { "rumble" to element(it) },
    ).toMap() + mapOf(
        "key" to element(device.key),
        "busid" to element(device.busid),
        "name" to element(device.name.take(100)),
        "vid" to element(device.vid),
        "pid" to element(device.pid),
        "state" to element(device.state),
        "reason" to element(device.reason),
        "kind" to element(device.kind),
    ),
)
