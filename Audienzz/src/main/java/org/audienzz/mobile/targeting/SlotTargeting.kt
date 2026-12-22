package org.audienzz.mobile.targeting

import org.json.JSONObject

/**
 * Key-values for one ad slot, sent on every auction of that slot only: to Google Ad Manager as
 * custom targeting, and to Prebid inside `app.content.keywords`.
 *
 * Two layers that add up: the slot's remote ad config (`targeting`) and the publisher's calls. A
 * key both set sends the values of both, each once; neither layer overrides the other. Within the
 * publisher layer a value set is replaced, not extended, by a later call for the same key — the
 * same as global targeting (`AudienzzTargetingParams.addGlobalTargeting`).
 *
 * A third layer holds the key-values the SDK computes for the slot ([SDK_OWNED_KEYS]: `au_bp`,
 * `au_sm`). Those names belong to the SDK alone: values under them from either layer above are
 * never sent, so a report on them always means what the SDK measured. Same as iOS.
 */
internal class SlotTargeting {
    private val publisher = LinkedHashMap<String, Set<String>>()
    private var remote: Map<String, Set<String>> = emptyMap()
    private var sdk: Map<String, Set<String>> = emptyMap()

    @Synchronized
    fun set(key: String, values: Collection<String>) {
        val cleanKey = cleanKey(key) ?: return
        val cleanValues = clean(values)
        if (cleanValues.isEmpty()) return
        publisher[cleanKey] = cleanValues
    }

    /** Like [set], but values that clean to nothing remove the key (as on iOS). */
    @Synchronized
    fun update(key: String, values: Collection<String>) {
        val cleanKey = cleanKey(key) ?: return
        val cleanValues = clean(values)
        if (cleanValues.isEmpty()) publisher.remove(cleanKey) else publisher[cleanKey] = cleanValues
    }

    /** Replaces the whole publisher layer; an empty map clears it. The remote layer is kept. */
    @Synchronized
    fun replace(targeting: Map<String, Collection<String>>) {
        publisher.clear()
        targeting.forEach { (key, values) -> set(key, values) }
    }

    @Synchronized
    fun remove(key: String) {
        publisher.remove(key.trim())
    }

    @Synchronized
    fun clear() {
        publisher.clear()
    }

    /** The slot's remote ad config layer. Replaces the previous remote layer as a whole. */
    @Synchronized
    fun setRemote(targeting: Map<String, Collection<String>>) {
        remote = targeting.mapNotNull { (key, values) ->
            val cleanKey = cleanKey(key)
            val cleanValues = clean(values)
            if (cleanKey == null || cleanValues.isEmpty()) null else cleanKey to cleanValues
        }.toMap()
    }

    /** Replaces the SDK layer (see [SDK_OWNED_KEYS]); keys outside that set are ignored. */
    @Synchronized
    fun setSdk(values: Map<String, String>) {
        sdk = values.filter { (key, value) -> key in SDK_OWNED_KEYS && value.isNotBlank() }
            .mapValues { (_, value) -> setOf(value) }
    }

    /**
     * Both layers together, keys sorted: a key both set has the values of both
     * (`position=wideboard_3` from the ad config plus `position=top` from the publisher). SDK-owned
     * keys come from the SDK layer only.
     */
    @Synchronized
    fun effective(): Map<String, Set<String>> {
        val merged = sortedMapOf<String, Set<String>>()
        remote.forEach { (key, values) -> merged[key] = values }
        publisher.forEach { (key, values) -> merged[key] = (merged[key].orEmpty() + values).toSortedSet() }
        SDK_OWNED_KEYS.forEach { merged.remove(it) }
        merged.putAll(sdk)
        return merged
    }

    companion object {
        /**
         * Keys only the SDK sets on a slot: `au_bp` (slot width, rounded down to 10), `au_sm`
         * (the matched size-mapping rule) and `au_teads` (Teads mediation on for the slot).
         * Dropped from the remote and publisher layers, and from global targeting.
         */
        val SDK_OWNED_KEYS: Set<String> = setOf("au_bp", "au_sm", "au_teads")

        /**
         * Trimmed, or null when blank or holding `,` or `=`: either would break the
         * `key=value,key=value` string Prebid receives.
         */
        private fun cleanKey(key: String): String? =
            key.trim().takeIf { it.isNotEmpty() && ',' !in it && '=' !in it }

        /**
         * Trimmed, blanks dropped, and a value holding commas split into several — global
         * targeting treats a comma the same way, and a comma inside `app.content.keywords` would
         * otherwise start a new pair.
         */
        private fun clean(values: Collection<String>): Set<String> =
            values.flatMap { it.split(",") }
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSortedSet()

        /**
         * The Prebid ad-unit-level ORTB config for one auction, or null when the slot has no
         * key-values (which also clears what an earlier auction set).
         *
         * Prebid deep-merges the ad unit's config over the global one, so only
         * `app.content.keywords` needs combining: it is a single string, and the slot's would
         * otherwise replace the global key-values for this slot instead of adding to them. The
         * global pairs are read from [globalOrtb] (the current global config), minus any key the
         * slot sets; then the slot's pairs, keys and values sorted.
         */
        fun prebidOrtbConfig(slot: Map<String, Set<String>>, globalOrtb: String?): String? {
            if (slot.isEmpty()) return null
            val globalKeywords = globalOrtb?.let {
                runCatching {
                    JSONObject(it).optJSONObject("app")
                        ?.optJSONObject("content")
                        ?.optString("keywords")
                }.getOrNull()
            }.orEmpty()
            val kept = globalKeywords.split(",")
                .map { it.trim() }
                .filter {
                    val key = it.substringBefore("=").trim()
                    it.isNotEmpty() && key !in slot.keys && key !in SDK_OWNED_KEYS
                }
            val slotPairs = slot.toSortedMap().flatMap { (key, values) ->
                values.sorted().map { "$key=$it" }
            }
            val keywords = (kept + slotPairs).joinToString(",")
            return JSONObject()
                .put("app", JSONObject().put("content", JSONObject().put("keywords", keywords)))
                .toString()
        }
    }
}
