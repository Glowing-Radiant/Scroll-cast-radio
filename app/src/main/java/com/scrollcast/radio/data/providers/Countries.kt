package com.scrollcast.radio.data.providers

import java.util.Locale

/** Country names and codes for providers that describe places in their own words. */
internal object Countries {
    /** English name for an ISO code, e.g. "gb" → "United Kingdom"; the code itself if unknown. */
    fun name(code: String): String {
        val upper = code.uppercase()
        return Locale("", upper).getDisplayCountry(Locale.ENGLISH).takeIf { it.isNotBlank() && it != upper } ?: upper
    }

    /**
     * The country a free-text location names, as an ISO code: a flag emoji anywhere, or a country
     * name at the end ("Milford, PA USA", "Hamburg, Germany"). Null when it can't tell.
     */
    fun codeIn(text: String): String? {
        flag(text)?.let { return it }
        val words = text.lowercase().replace(NOT_LETTER, " ").trim().replace(SPACES, " ")
        if (words.isEmpty()) return null
        return byName.firstOrNull { (name, _) -> words == name || words.endsWith(" $name") }?.second?.takeIf { it.isNotEmpty() }
    }

    /** A regional-indicator pair such as 🇩🇪 → "DE". */
    private fun flag(text: String): String? {
        val points = text.codePoints().toArray()
        for (i in 0 until points.size - 1) {
            val a = points[i] - REGIONAL_A
            val b = points[i + 1] - REGIONAL_A
            if (a in 0..25 && b in 0..25) return "${'A' + a}${'A' + b}"
        }
        return null
    }

    /** Lower-case names, longest first so "south africa" wins over "africa"-like endings. */
    private val byName: List<Pair<String, String>> by lazy {
        val official = Locale.getISOCountries().map { name(it).lowercase().replace(NOT_LETTER, " ").trim().replace(SPACES, " ") to it }
        // Aliases first: the sort is stable, so they win over an official name spelled the same.
        (ALIASES + official).filter { it.first.isNotEmpty() }.sortedByDescending { it.first.length }
    }

    private val ALIASES = listOf(
        "uk" to "GB", "u k" to "GB", "england" to "GB", "scotland" to "GB", "wales" to "GB", "great britain" to "GB",
        "northern ireland" to "GB", "usa" to "US", "us" to "US", "u s a" to "US", "united states of america" to "US",
        "holland" to "NL", "czech republic" to "CZ", "deutschland" to "DE", "korea" to "KR", "russian federation" to "RU",
        // Places named like countries elsewhere; an empty code means "can't tell".
        "new mexico" to "US", "new jersey" to "US", "new england" to "US", "new south wales" to "AU", "georgia" to "",
    )

    private const val REGIONAL_A = 0x1F1E6
    private val NOT_LETTER = Regex("[^\\p{L}]+")
    private val SPACES = Regex(" +")
}
