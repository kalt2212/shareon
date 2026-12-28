package app.shareon.core

import java.util.Locale

/**
 * Two-language UI text (Spanish / English). Spanish when the device language is Spanish, English otherwise.
 * The app sets [es] at start-up; core code and the UI call [t] with both versions side by side.
 */
object L {
    @Volatile var es: Boolean = Locale.getDefault().language == "es"
    fun t(es: String, en: String): String = if (this.es) es else en

    /** "1 elemento" / "3 elementos": [one] and [many] are given as (Spanish, English) pairs. */
    fun n(count: Int, one: Pair<String, String>, many: Pair<String, String>): String =
        "$count " + if (count == 1) t(one.first, one.second) else t(many.first, many.second)
}
