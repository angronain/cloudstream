package com.lagradost.cloudstream4.desktop.data

/** When a profile last opened each page, setting, extension and action from the quick search. Titles are not in it, the history has them */
class QuickUses(private val store: JsonFileStore, private val now: () -> Long = System::currentTimeMillis) {
    private val lock = Any()

    fun all(): Map<String, Long> = synchronized(lock) { store.get(KEY, emptyMap()) }

    fun used(id: String) = synchronized(lock) {
        store.set(KEY, (all() + (id to now())).entries.sortedByDescending { it.value }.take(KEPT).associate { it.key to it.value })
    }

    private companion object {
        const val KEY = "quickSearchUses"
        const val KEPT = 60
    }
}
