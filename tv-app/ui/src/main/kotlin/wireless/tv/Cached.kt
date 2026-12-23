package wireless.tv

/** A value read once and again after [clear]. Safe to use from any thread. */
internal class Cached<T : Any>(private val read: () -> T) {
    private var value: T? = null

    @Synchronized
    fun get(): T = value ?: read().also { value = it }

    @Synchronized
    fun clear() {
        value = null
    }
}
