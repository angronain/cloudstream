package com.lagradost.cloudstream4.desktop.ui

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.videoskip.SkipType

/** Intro and credits times of anime episodes from AniSkip (api.aniskip.com), found by MyAnimeList id */
object AniSkip {
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Interval(val startTime: Double, val endTime: Double)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Result(val interval: Interval, val skipType: String)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Response(val found: Boolean = false, val results: List<Result> = emptyList())

    suspend fun stamps(malId: Int, episode: Int, lengthMs: Long): List<SkipStamp> = try {
        val types = listOf("op", "ed", "mixed-op", "mixed-ed", "recap").joinToString("&") { "types[]=$it" }
        val text = app.get("https://api.aniskip.com/v2/skip-times/$malId/$episode?$types&episodeLength=${lengthMs / 1000}").text
        parse(text)
    } catch (t: Throwable) {
        // Most episodes are simply not in the database
        logError(t)
        emptyList()
    }

    fun parse(text: String): List<SkipStamp> = mapper.readValue<Response>(text).results.mapNotNull {
        val type = when (it.skipType) {
            "op" -> SkipType.Opening
            "ed" -> SkipType.Ending
            "mixed-op" -> SkipType.MixedOpening
            "mixed-ed" -> SkipType.MixedEnding
            "recap" -> SkipType.Recap
            else -> return@mapNotNull null
        }
        SkipStamp((it.interval.startTime * 1000).toLong(), (it.interval.endTime * 1000).toLong(), type)
    }
}
