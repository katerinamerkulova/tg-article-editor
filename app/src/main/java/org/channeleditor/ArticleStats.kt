package org.channeleditor

internal object ArticleStats {
    private val word = Regex("""[\p{L}\p{N}]+(?:[-‑’'][\p{L}\p{N}]+)*""")
    fun label(text: String): String {
        val n = word.findAll(text).count()
        val unit = when {
            n % 100 in 11..14 -> "слов"
            n % 10 == 1 -> "слово"
            n % 10 in 2..4 -> "слова"
            else -> "слов"
        }
        return "$n $unit · ≈ ${(n + 199) / 200} мин чтения"
    }
}
