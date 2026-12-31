package dev.tether.app.data

/** The session on screen, as far as the phone knows it. */
data class OpenSession(
    val id: String,
    val session: SessionSummary? = null,
    val items: List<Item> = emptyList(),
    val hasMore: Boolean = false,
    val pending: List<PendingRequest> = emptyList(),
    /** The reply being written, before it becomes an item. */
    val partial: String = "",
    val mode: String? = null,
    val model: String? = null,
    val loading: Boolean = true,
    val error: String? = null,
) {
    fun loaded(detail: SessionDetail) = copy(
        session = detail.session,
        items = detail.items,
        hasMore = detail.hasMore,
        pending = detail.pending,
        partial = detail.partial,
        mode = detail.mode,
        model = detail.model,
        loading = false,
        error = null,
    )

    /** Applying the same event twice gives the same result, so events may overlap with a load. */
    fun apply(event: BridgeEvent): OpenSession = when (event) {
        is BridgeEvent.Session -> if (event.sessionId != id) this else copy(
            session = session?.copy(state = event.state),
            mode = event.mode ?: mode,
            model = event.model ?: model,
        )

        is BridgeEvent.Items -> if (event.sessionId != id) this else copy(
            items = items.upsert(event.items),
            partial = if (event.items.any { it is Item.Assistant }) "" else partial,
        )

        is BridgeEvent.Partial -> when {
            event.sessionId != id -> this
            event.offset == 0 -> copy(partial = event.text)
            event.offset == partial.length -> copy(partial = partial + event.text)
            else -> this // A piece went missing; the finished item will bring the whole text.
        }

        is BridgeEvent.Pending -> if (event.sessionId != id) this else copy(pending = event.pending)
        else -> this
    }
}

fun List<Item>.upsert(changes: List<Item>): List<Item> {
    val result = toMutableList()
    for (change in changes) {
        val index = result.indexOfLast { it.id == change.id }
        if (index >= 0) result[index] = change else result += change
    }
    return result
}

/** The alerts that a phone without a connection didn't get, judged by how each session's state changed. */
fun missedSince(before: List<SessionSummary>?, now: List<SessionSummary>): List<BridgeEvent.Attention> {
    val was = before.orEmpty().associate { it.id to it.state }
    return now.mapNotNull { session ->
        val old = was[session.id]
        when {
            session.state == old -> null
            session.state == SessionState.NeedsYou ->
                BridgeEvent.Attention(session.id, "needs_you", session.title, "Waiting for an answer.")

            session.state == SessionState.Idle && old != null ->
                BridgeEvent.Attention(session.id, "finished", session.title, "Finished while this phone was offline.")

            else -> null
        }
    }
}
