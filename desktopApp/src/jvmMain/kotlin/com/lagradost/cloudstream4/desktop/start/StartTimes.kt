package com.lagradost.cloudstream4.desktop.start

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import com.lagradost.cloudstream4.desktop.data.AppLog
import java.util.concurrent.ConcurrentHashMap

/** What a start goes through, in the order it usually happens */
enum class StartStep(val label: String) {
    /** Java is up and the app's own code begins */
    Main("main"),
    /** The window's first picture */
    Window("window"),
    /** Home has something to show: the library, or a source's rows */
    Home("home"),
    /** Every extension is loaded */
    Extensions("extensions"),
}

/** How long a start took, as one line in the log, so a slow one on someone else's computer can be looked at */
object StartTimes {
    private val reached = ConcurrentHashMap<StartStep, Long>()
    @Volatile
    private var isLogged = false

    /** Only the first time counts */
    fun mark(step: StartStep) {
        if (isLogged || reached.putIfAbsent(step, System.currentTimeMillis()) != null) return
        if (step == StartStep.Extensions) log()
    }

    private fun log() {
        isLogged = true
        runCatching {
            val start = ProcessHandle.current().info().startInstant().orElse(null)?.toEpochMilli() ?: return
            AppLog.log(describe(start, reached, System.getProperty("java.vm.info").orEmpty()))
        }
    }

    /** [vmInfo] is Java's own line about itself, "mixed mode, sharing" when it uses an archive of classes */
    internal fun describe(start: Long, reached: Map<StartStep, Long>, vmInfo: String): String {
        val steps = StartStep.entries.mapNotNull { step -> reached[step]?.let { "${step.label} ${it - start} ms" } }
        return "Start: ${steps.joinToString()}, ${if ("sharing" in vmInfo) "with" else "without"} an archive of classes"
    }
}

/** Marks [step] when this is drawn for the first time */
fun Modifier.marksStart(step: StartStep): Modifier = drawBehind { StartTimes.mark(step) }
