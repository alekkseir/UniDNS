package io.github.alekkseir.unidns

/** Accept complete callback snapshots only. All mutations run on the service handler. */
internal class NetworkPool<T : Any> {
    private data class Entry(
        var preference: Int? = null,
        var strict: Boolean? = null,
        var blocked: Boolean = false
    )

    private val entries = linkedMapOf<T, Entry>()
    fun available(key: T) { entries[key] = Entry() }
    fun lost(key: T) { entries.remove(key) }
    fun blocked(key: T, value: Boolean) { entries[key]?.blocked = value }
    fun properties(key: T, strict: Boolean) { entries[key]?.strict = strict }
    fun capabilities(key: T, valid: Boolean, cellular: Boolean) {
        entries[key]?.preference = when {
            !valid -> null
            cellular -> 1
            else -> 0
        }
    }

    fun isCellular(key: T) = entries[key]?.preference == 1
    fun usable(key: T) = entries[key]?.let { !it.blocked && it.preference != null && it.strict == false } == true
    val selected: T? get() = entries.filterValues {
        !it.blocked && it.preference != null && it.strict == false
    }.minByOrNull { it.value.preference!! }?.key
    val hasPrivateDns get() = entries.values.any { it.strict == true }
    fun clear() = entries.clear()
}
