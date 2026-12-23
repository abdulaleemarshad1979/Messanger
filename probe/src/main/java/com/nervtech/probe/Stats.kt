package com.nervtech.probe

/** [sentNs] and [backNs] are indexed by sequence number, on the sender's clock only; backNs 0 = never came back. */
fun summarize(sentNs: LongArray, backNs: LongArray): String {
    val rtt = sentNs.indices.filter { backNs[it] != 0L }.map { (backNs[it] - sentNs[it]) / 1e6 }.sorted()
    // Longest silence between arrivals: a link that stalls then bursts shows here, not in the loss figure.
    val gap = backNs.filter { it != 0L }.sorted().zipWithNext { a, b -> (b - a) / 1e6 }.maxOrNull() ?: 0.0
    // Nearest rank.
    fun p(q: Int) = if (rtt.isEmpty()) "-" else "%.0f".format(java.util.Locale.US, rtt[(q * rtt.size + 99) / 100 - 1])
    val loss = if (sentNs.isEmpty()) 0.0 else 100.0 * (sentNs.size - rtt.size) / sentNs.size
    return "sent=${sentNs.size} back=${rtt.size} loss=${"%.1f".format(java.util.Locale.US, loss)}% " +
        "rtt_ms p50=${p(50)} p95=${p(95)} p99=${p(99)} max=${p(100)} longest_gap_ms=${"%.0f".format(java.util.Locale.US, gap)}"
}
