package wireless.usb

/** Endpoint address to transfer type, read once and again after [clear]. Not safe for two threads at once. */
class EndpointCache(private val read: () -> Map<Int, Int>) {
    private var types: Map<Int, Int>? = null

    operator fun get(address: Int): Int? = (types ?: read().also { types = it })[address]

    fun clear() {
        types = null
    }
}
