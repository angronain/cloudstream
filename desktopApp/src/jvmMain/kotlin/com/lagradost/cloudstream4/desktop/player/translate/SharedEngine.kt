package com.lagradost.cloudstream4.desktop.player.translate

/** One engine for everything that is translated at the moment. It only runs, and takes memory, while there is something. */
internal class SharedEngine(private val create: () -> TranslationEngine?) {
    private class Used(val engine: TranslationEngine) {
        var users = 0
    }

    private var current: Used? = null

    /** Null when there is none on this computer. It ends as soon as [block] does, unless someone else uses it. */
    suspend fun <T> use(block: suspend (TranslationEngine) -> T): T? {
        val used = synchronized(this) { (current ?: create()?.let(::Used)?.also { current = it })?.also { it.users++ } } ?: return null
        try {
            return block(used.engine)
        } finally {
            synchronized(this) {
                if (--used.users == 0) {
                    used.engine.close()
                    if (current === used) current = null
                }
            }
        }
    }

    /** Whoever uses it now gets an error, the files are about to be deleted or the app ends */
    @Synchronized
    fun stop() {
        current?.engine?.close()
        current = null
    }

    companion object {
        val ofApp = SharedEngine {
            val setup = TranslatorSetup
            setup.pack?.takeIf { setup.isReady }?.let { LlamaServer(setup.folder.program(it), setup.folder.model(it), TranslatorPackage.MODEL_NAME, setup.folder.noGraphics) }
        }
    }
}
