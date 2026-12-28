package board

/** USD per million tokens. Claude first-party API list prices, checked December 2026. */
data class Price(val input: Double, val output: Double, val cacheRead: Double) {
    val cacheWrite get() = input * 1.25 // 5-minute cache
    val cacheWrite1h get() = input * 2 // 1-hour cache
}

private val prices = mapOf(
    "claude-fable-5-2" to Price(8.0, 40.0, 0.20),
    "claude-fable-5-1" to Price(10.0, 50.0, 0.25),
    "claude-opus-5-6" to Price(4.0, 20.0, 0.20),
    "claude-opus-5-5" to Price(4.0, 20.0, 0.20),
    "claude-opus-5" to Price(5.0, 25.0, 0.50),
    "claude-sonnet-5-6" to Price(2.0, 10.0, 0.10),
    "claude-sonnet-5-5" to Price(2.0, 10.0, 0.10),
    "claude-sonnet-5" to Price(2.0, 10.0, 0.20),
    "claude-haiku-5-5" to Price(0.10, 0.50, 0.01),
    "claude-haiku-4-5" to Price(1.0, 5.0, 0.10),
    "gpt-oss:20b" to Price(0.0, 0.0, 0.0), // local, through Ollama
)
private val haikuLongPrompt = Price(0.50, 2.50, 0.05)

/** Null when the model's price isn't known. */
fun costOf(u: Usage): Double? {
    u.costUsd?.let { return it }
    // Claude Code writes names like claude-fable-5-2[1m] or with a date at the end.
    val model = u.model.substringBefore('[').replace(Regex("-20\\d{6}$"), "")
    var p = prices[model] ?: return null
    val prompt = u.inputTokens + u.cacheReadTokens + u.cacheWriteTokens + u.cacheWrite1hTokens
    if (model == "claude-haiku-5-5" && (u.longPrompt || prompt > 100_000)) p = haikuLongPrompt
    return (u.inputTokens * p.input + u.outputTokens * p.output +
        u.cacheReadTokens * p.cacheRead + u.cacheWriteTokens * p.cacheWrite + u.cacheWrite1hTokens * p.cacheWrite1h) / 1_000_000
}
