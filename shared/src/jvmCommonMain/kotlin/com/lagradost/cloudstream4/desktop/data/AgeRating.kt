package com.lagradost.cloudstream4.desktop.data

/**
 * The age a rating is for. Every country has its own system, and some have different ones for movies and television,
 * whose names do not overlap.
 */
object AgeRating {
    private const val ALL = 0
    private const val ADULTS = 18

    /** "Parental guidance" names no age. The usual reading is that children who go to school can see it */
    private const val GUIDANCE = 7

    private val systems: Map<String, Map<String, Int>> = mapOf(
        "US" to mapOf(
            "G" to ALL, "PG" to GUIDANCE, "PG-13" to 13, "R" to 17, "NC-17" to 18, "X" to ADULTS,
            // On television PG warns of more than in the cinema
            "TV-Y" to ALL, "TV-G" to ALL, "TV-Y7" to 7, "TV-Y7-FV" to 7, "TV-PG" to 10, "TV-14" to 14, "TV-MA" to 17,
        ),
        "GB" to mapOf("U" to ALL, "UC" to ALL, "PG" to GUIDANCE, "12" to 12, "12A" to 12, "15" to 15, "18" to 18, "R18" to ADULTS),
        "FR" to mapOf("U" to ALL, "TP" to ALL, "10" to 10, "12" to 12, "14" to 14, "16" to 16, "18" to 18, "X" to ADULTS),
        "DE" to mapOf("0" to ALL, "6" to 6, "12" to 12, "16" to 16, "18" to 18),
        "IE" to mapOf("G" to ALL, "PG" to GUIDANCE, "12A" to 12, "12PG" to 12, "15A" to 15, "15PG" to 15, "GA" to ALL, "CH" to ALL, "YA" to 12, "PS" to 15, "MA" to 18),
        "CA" to mapOf(
            "G" to ALL, "PG" to GUIDANCE, "14A" to 14, "18A" to 18, "R" to 18, "A" to ADULTS,
            "C" to ALL, "C8" to 8, "14+" to 14, "18+" to 18,
        ),
        "AU" to mapOf(
            "G" to ALL, "PG" to GUIDANCE, "M" to 15, "MA15+" to 15, "MA 15+" to 15, "R18+" to 18, "R 18+" to 18, "X18+" to ADULTS, "X 18+" to ADULTS,
            "P" to ALL, "C" to ALL, "AV15+" to 15,
        ),
        "NZ" to mapOf("G" to ALL, "PG" to GUIDANCE, "M" to 16, "R" to ADULTS),
        "ES" to mapOf("A" to ALL, "AI" to ALL, "A/I" to ALL, "APTA" to ALL, "TP" to ALL, "INFANTIL" to ALL, "ERI" to ALL, "X" to ADULTS),
        "IT" to mapOf("T" to ALL, "BA" to 7),
        "NL" to mapOf("AL" to ALL),
        "BE" to mapOf("AL" to ALL, "KT" to ALL, "KNT" to 16),
        "PT" to mapOf("PÚBLICOS" to ALL, "T" to ALL, "P" to ADULTS),
        "BR" to mapOf("L" to ALL, "AL" to ALL),
        "SE" to mapOf("BTL" to ALL),
        "DK" to mapOf("A" to ALL),
        "NO" to mapOf("A" to ALL),
        "FI" to mapOf("S" to ALL, "T" to ALL),
        "JP" to mapOf("G" to ALL, "PG12" to 12, "R15+" to 15, "R18+" to 18),
        "KR" to mapOf("ALL" to ALL, "RESTRICTED SCREENING" to ADULTS),
        "IN" to mapOf("U" to ALL, "UA" to 12, "U/A" to 12, "A" to ADULTS, "S" to ADULTS),
        "MX" to mapOf("AA" to ALL, "A" to ALL, "B" to 12, "B-15" to 15, "B15" to 15, "C" to 18, "D" to ADULTS),
        "AR" to mapOf("ATP" to ALL),
        "RU" to mapOf("0+" to ALL),
        "HK" to mapOf("I" to ALL, "IIA" to 12, "IIB" to 15, "III" to 18),
        "TW" to mapOf("G" to ALL, "P" to 6, "PG" to 12, "R" to 18),
        "SG" to mapOf("G" to ALL, "PG" to GUIDANCE),
    )

    private val number = Regex("""\d{1,2}""")

    /**
     * The age [rating] is for in [country], a code like FR. Null when it is not a rating, like NR for not rated, or not
     * one that is known.
     */
    fun age(country: String, rating: String): Int? {
        val code = rating.trim().uppercase()
        if (code.isEmpty()) return null
        systems[country.uppercase()]?.let { system ->
            system[code]?.let { return it }
            // These have no other ones, "12" on an American title is a mistake and not an age
            if (country.uppercase() in NAMED_ONLY) return null
        }
        // Most others name the age: "-12", "16+", "M/12", "FSK 16", "VM14", "K-7"
        return number.findAll(code).singleOrNull()?.value?.toInt()?.takeIf { it <= 21 }
    }

    private val NAMED_ONLY = setOf("US")

    /** Asked in this order when the user's country did not rate a title, the first ones rate the most of them */
    private val fallbacks = listOf("US", "GB", "DE", "FR", "CA", "AU")

    /**
     * How old someone should be for a title with [ratings] by country: what the user's [country] says, else one of the
     * larger ones, else the strictest there is. A country with several, as for a longer version, counts with its strictest.
     */
    fun age(ratings: Map<String, List<String>>, country: String): Int? {
        fun of(code: String) = ratings[code]?.mapNotNull { age(code, it) }?.maxOrNull()
        return (listOf(country.uppercase()) + fallbacks).firstNotNullOfOrNull(::of) ?: ratings.keys.mapNotNull(::of).maxOrNull()
    }

    /** The least age the [rating] of an extension can mean, which does not say from which country it is */
    fun atLeast(rating: String): Int? = systems.values.mapNotNull { it[rating.trim().uppercase()] }.minOrNull() ?: age("", rating)
}
