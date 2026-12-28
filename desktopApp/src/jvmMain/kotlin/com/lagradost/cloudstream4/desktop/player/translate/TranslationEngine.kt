package com.lagradost.cloudstream4.desktop.player.translate

/** Runs the model. Everything around it is the same whatever runs it, and is tested with one that only pretends. */
internal interface TranslationEngine : AutoCloseable {
    /** Which model it is, translations of another one are not mixed with its own */
    val model: String

    /**
     * The model's whole answer. Starts the engine when it does not run yet. Cancelling stops the work, and a
     * [TranslationEngineException] means that there will be no answers anymore.
     */
    suspend fun answer(request: TranslationRequest): String

    /** Stops at once, also in the middle of an answer. It starts again when it is asked something. */
    override fun close()
}

internal class TranslationEngineException(message: String, cause: Throwable? = null) : Exception(message, cause)
