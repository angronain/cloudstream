package com.lagradost.cloudstream4.desktop.data

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.convertValue
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.mvvm.logError
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A small persistent key-value store backed by a single JSON file.
 * Changes are written in the background at most once per [SAVE_DELAY_MS], playback saves its position
 * every few seconds and rewriting the whole file each time would keep the disk and the UI thread busy.
 * The file is replaced atomically, [flushAll] writes pending changes right away (used when the app quits).
 */
class JsonFileStore(private val file: File) {
    private val lock = Any()
    private val savePending = AtomicBoolean(false)

    init {
        stores += this
    }
    private val root: ObjectNode = synchronized(lock) {
        try {
            if (file.exists()) mapper.readTree(file) as? ObjectNode else null
        } catch (t: Throwable) {
            logError(t)
            // Keep the broken file around instead of silently discarding the user's data
            file.copyTo(File(file.path + ".broken"), overwrite = true)
            null
        } ?: mapper.createObjectNode()
    }

    fun keys(): List<String> = synchronized(lock) { root.fieldNames().asSequence().toList() }

    fun node(key: String): JsonNode? = synchronized(lock) { root.get(key) }

    inline fun <reified T> get(key: String): T? {
        val value = node(key) ?: return null
        return try {
            mapper.convertValue<T>(value)
        } catch (t: Throwable) {
            logError(t)
            null
        }
    }

    inline fun <reified T> get(key: String, default: T): T = get<T>(key) ?: default

    fun set(key: String, value: Any?) {
        synchronized(lock) {
            if (value == null) root.remove(key) else root.set<JsonNode>(key, mapper.valueToTree(value))
        }
        scheduleSave()
    }

    fun remove(key: String) = set(key, null)

    fun clear() {
        synchronized(lock) {
            root.removeAll()
        }
        scheduleSave()
    }

    private fun scheduleSave() {
        if (savePending.compareAndSet(false, true)) writer.schedule(Runnable { save() }, SAVE_DELAY_MS, TimeUnit.MILLISECONDS)
    }

    /** Writes pending changes now, on the calling thread */
    fun flush() {
        if (savePending.get()) save()
    }

    private val fileLock = Any()
    private var isDeleted = false

    /** Removes the file for good, changes that are still made or waiting are not written anymore */
    fun delete(): Unit = synchronized(fileLock) {
        isDeleted = true
        stores -= this
        file.delete()
    }

    private fun save(): Unit = synchronized(fileLock) {
        if (isDeleted) return@synchronized
        // Cleared before taking the snapshot, so changes made while writing schedule another save
        if (!savePending.getAndSet(false)) return@synchronized
        try {
            val bytes = synchronized(lock) { mapper.writeValueAsBytes(root) }
            file.parentFile?.mkdirs()
            val temp = File(file.path + ".tmp")
            temp.writeBytes(bytes)
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (t: Throwable) {
            logError(t)
        }
    }

    companion object {
        private const val SAVE_DELAY_MS = 1_000L
        private val stores = java.util.concurrent.CopyOnWriteArrayList<JsonFileStore>()
        private val writer = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "JsonFileStore").apply { isDaemon = true }
        }

        /** Writes every store's pending changes now, on the calling thread */
        fun flushAll() = stores.forEach { it.flush() }
    }
}
