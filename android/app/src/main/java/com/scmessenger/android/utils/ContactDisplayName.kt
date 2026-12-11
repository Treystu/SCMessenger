package com.scmessenger.android.utils

import uniffi.api.Contact

/**
 * Dual-nickname contact naming (localNickname vs chosen nickname).
 *
 * - [Contact.localNickname] is the name the USER manually entered. It is
 *   PRIMARY everywhere (conversation list, chat title, contact list).
 * - [Contact.nickname] is the peer's own self-reported identifier received
 *   via the scm.message.identity.v1 envelope / ledger. It is SECONDARY:
 *   shown in parentheses next to the primary when both exist and differ.
 *
 * Legacy records whose `nickname` holds a synthetic "peer-xxxxxx" placeholder
 * are treated as blank so a real self-reported name can surface instead.
 */
data class ContactDisplayNames(
    val primary: String?,
    val secondary: String?
)

fun normalizeContactNickname(value: String?): String? {
    return value?.trim()?.takeIf { it.isNotEmpty() }
}

fun isSyntheticFallbackNickname(value: String?): Boolean {
    val normalized = normalizeContactNickname(value)?.lowercase() ?: return false
    return normalized.startsWith("peer-")
}

/**
 * Resolve primary (user-set local nickname) and secondary (peer's chosen
 * nickname) separately so callers can style them differently.
 */
fun Contact.displayNames(): ContactDisplayNames {
    val primary = normalizeContactNickname(localNickname)
    val secondaryRaw = normalizeContactNickname(nickname)
        ?.takeUnless { isSyntheticFallbackNickname(it) }
    val secondary = secondaryRaw?.takeIf { it != primary }
    return ContactDisplayNames(primary = primary, secondary = secondary)
}

/**
 * Resolve user-defined localNickname across merge sources (discovery, ledger,
 * contact record). A real (non-synthetic) EXISTING value always wins —
 * discovery/ledger must never replace a user-set name. Only fills when
 * existing is blank/synthetic. This stops localNickname vs federated-nickname
 * display flip-flops caused by last-writer-wins merges.
 */
fun resolveLocalNickname(incoming: String?, existing: String?): String? {
    val existingReal = normalizeContactNickname(existing)
        ?.takeUnless { isSyntheticFallbackNickname(it) }
    if (existingReal != null) return existingReal
    val incomingReal = normalizeContactNickname(incoming)
        ?.takeUnless { isSyntheticFallbackNickname(it) }
    if (incomingReal != null) return incomingReal
    return normalizeContactNickname(existing) ?: normalizeContactNickname(incoming)
}

/**
 * Combined display name for lists/titles:
 * both present -> "primary (secondary)"; either alone; else [fallbackId].
 */
fun Contact.displayName(fallbackId: String): String {
    val names = displayNames()
    val primary = names.primary
    val secondary = names.secondary
    return when {
        primary != null && secondary != null -> "$primary ($secondary)"
        primary != null -> primary
        secondary != null -> secondary
        else -> fallbackId.trim().ifEmpty { normalizeContactNickname(nickname) ?: "" }
    }
}

/**
 * FIELD-LOG CURE L6 (#831): the synthetic placeholder label for a peer whose
 * name has not been exchanged yet — "peer-<first 8 of the id>". This is the
 * same synthetic form auto-created contact records already carry in their
 * nickname field (see [isSyntheticFallbackNickname]); it presents an honest
 * "unnamed peer" state. The raw identity hash must never be presented AS a
 * name: the field build rendered the chat title as the truncated hash
 * ("6b7417547a22..."), which reads as an identifier, not a person, and
 * masquerades as a resolved name.
 */
fun syntheticPeerLabel(peerId: String): String {
    val id = peerId.trim()
    return if (id.isEmpty()) "peer-unknown" else "peer-" + id.take(8).lowercase()
}

/**
 * Display name for a contact, falling back to the honest unnamed-peer
 * placeholder ([syntheticPeerLabel]) when no name has been exchanged yet —
 * never to the raw identity hash.
 */
fun Contact.displayNameOrUnnamed(peerId: String): String =
    displayName(syntheticPeerLabel(peerId))
