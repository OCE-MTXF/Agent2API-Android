package com.agent2api.core

/**
 * Port of the Agent2API v3.7.7 hidden-model visibility policy (task-27 / P3-8).
 *
 * Upstream anchors (v3.7.7):
 * - `desktop-tauri/src-tauri/server/src/server/core/providers/adapter.rs:2650-2703`
 *   (`visibility_entries` / `seed_hidden_visibility_for` / `seed_hidden_visibility_defaults`).
 * - `desktop-tauri/src-tauri/server/src/server/core/model_rules/seeds.rs:144-200`
 *   (`apply_hidden_disabled` / `seed_hidden_disabled`).
 * - `desktop-tauri/src-tauri/server/src/server/core/model_rules/mod.rs:183-205`
 *   (`RuleEntry` / `RuleEntry::matches`), `:576-579` (`default_enabled`).
 *
 * The port is deliberately pure and stateless: it plans mutations over an immutable
 * [HvpRuleState] snapshot and returns the resulting state. It never touches storage, so
 * it can be called before a catalog refresh (seed) and again afterwards (re-seed), and it
 * is safe to unit test without Android/PluginHost dependencies.
 *
 * Semantic contract:
 * 1. A model entry is classified as HIDDEN when `visibility` is exactly `hidden`
 *    (trimmed, ASCII case-insensitive), SHOWN for `shown` / `visible`, and UNDECLARED for
 *    any other *present* visibility string. A missing / non-string visibility skips the
 *    entry entirely; a blank id also skips it. Ids are trimmed, order and duplicates are
 *    preserved.
 * 2. Only providers with at least one HIDDEN entry are seeded. A blank provider is never
 *    seeded.
 * 3. The first time a HIDDEN model is seen, the marker `<provider>:<id>` prefixed with
 *    `visibility:` is recorded even if the model is already disabled (e.g. by a legacy
 *    global rule or a previous run). The marker is never removed, so a user who manually
 *    re-enables the model is not overridden by later seeds.
 * 4. A hidden model is added to `disabled` only when no entry already disables it for that
 *    provider, where a disabled entry with a null provider is a legacy global rule.
 * 5. Comparisons of ids, providers and seeded markers are ASCII case-insensitive only,
 *    matching Rust `eq_ignore_ascii_case` (not Kotlin's Unicode-aware equalsIgnoreCase).
 */
enum class HvpVisibility(val wireValue: String) {
    HIDDEN("hidden"),
    SHOWN("shown"),
    UNDECLARED("undeclared"),
}

/**
 * Catalog view needed by [HiddenVisibilityPolicy.classify].
 *
 * [visibility] is `null` when the provider payload has no string `visibility` field:
 * upstream skips such entries instead of calling them "undeclared". An empty/blank
 * *present* string is UNDECLARED.
 */
data class HvpCatalogModel(
    val id: String?,
    val visibility: String? = null,
)

data class HvpVisibilityEntry(
    val id: String,
    val visibility: HvpVisibility,
)

/**
 * Mirrors upstream `model_rules::RuleEntry`.
 *
 * A null [provider] is a legacy global rule and matches every provider.
 */
data class HvpRuleEntry(
    val provider: String?,
    val id: String,
) {
    fun matches(provider: String, id: String): Boolean {
        if (!hvpAsciiEqualsIgnoreCase(this.id, id)) return false
        val ruleProvider = this.provider ?: return true
        return hvpAsciiEqualsIgnoreCase(ruleProvider, provider)
    }
}

/**
 * Immutable snapshot of the two pieces of upstream `ModelRules` that this policy touches:
 * `disabled` rules and `seeded` marker strings. Persistence is intentionally out of scope.
 */
data class HvpRuleState(
    val disabled: List<HvpRuleEntry> = emptyList(),
    val seeded: List<String> = emptyList(),
) {
    fun isDisabled(provider: String, id: String): Boolean =
        disabled.any { it.matches(provider, id) }

    fun isSeeded(provider: String, id: String): Boolean {
        val key = HiddenVisibilityPolicy.seededKey(provider, id)
        return seeded.any { hvpAsciiEqualsIgnoreCase(it, key) }
    }

    fun defaultEnabled(provider: String, id: String): Boolean = !isDisabled(provider, id)
}

/**
 * Result of seeding one provider.
 *
 * [state] is the snapshot to persist; [addedSeededKeys] and [disabledModelIds] are the exact
 * mutations the caller must apply (marker writes and `enabled = false` writes respectively).
 * [summary] is null when nothing was disabled, matching upstream `seed_hidden_disabled`.
 */
data class HvpVisibilitySeedPlan(
    val provider: String,
    val attempted: Boolean,
    val hiddenModelIds: List<String>,
    val addedSeededKeys: List<String>,
    val disabledModelIds: List<String>,
    val state: HvpRuleState,
    val summary: String?,
) {
    val changed: Boolean
        get() = addedSeededKeys.isNotEmpty() || disabledModelIds.isNotEmpty()
}

data class HvpBatchSeedResult(
    val plans: List<HvpVisibilitySeedPlan>,
    val state: HvpRuleState,
    val summaries: List<String>,
) {
    val changed: Boolean
        get() = plans.any { it.changed }
}

object HiddenVisibilityPolicy {
    /**
     * Prefix of persisted marker strings. Upstream format is
     * `visibility:<trimmed provider>:<trimmed model id>`.
     */
    const val SEEDED_PREFIX: String = "visibility"

    fun seededKey(provider: String, id: String): String =
        "${SEEDED_PREFIX}:${provider.trim()}:${id.trim()}"

    /**
     * Classify a provider catalog exactly like upstream `visibility_entries`.
     *
     * Entries with a missing/blank id or a missing/non-string visibility are skipped.
     * The returned list preserves input order and duplicates.
     */
    fun classify(models: List<HvpCatalogModel>): List<HvpVisibilityEntry> {
        val entries = ArrayList<HvpVisibilityEntry>(models.size)
        for (model in models) {
            val id = model.id?.trim() ?: continue
            if (id.isEmpty()) continue
            val raw = model.visibility ?: continue
            val normalized = raw.trim()
            val visibility = when {
                hvpAsciiEqualsIgnoreCase(normalized, "hidden") -> HvpVisibility.HIDDEN
                hvpAsciiEqualsIgnoreCase(normalized, "shown") ||
                    hvpAsciiEqualsIgnoreCase(normalized, "visible") -> HvpVisibility.SHOWN
                else -> HvpVisibility.UNDECLARED
            }
            entries += HvpVisibilityEntry(id, visibility)
        }
        return entries
    }

    /**
     * Plan seeding for one provider's catalog.
     *
     * [label] is the user-facing provider label from upstream `providers::label_of`; when it
     * is null or blank the trimmed provider id is used in the summary.
     */
    fun plan(
        provider: String,
        models: List<HvpCatalogModel>,
        state: HvpRuleState = HvpRuleState(),
        label: String? = null,
    ): HvpVisibilitySeedPlan = planEntries(provider, classify(models), state, label)

    /**
     * Core planner, usable when the caller already classified a provider catalog.
     */
    fun planEntries(
        provider: String,
        entries: List<HvpVisibilityEntry>,
        state: HvpRuleState = HvpRuleState(),
        label: String? = null,
    ): HvpVisibilitySeedPlan {
        val trimmedProvider = provider.trim()
        val hiddenIds = entries
            .filter { it.visibility == HvpVisibility.HIDDEN }
            .mapNotNull { entry ->
                entry.id.trim().takeIf { id -> id.isNotEmpty() }
            }
        if (trimmedProvider.isEmpty() || hiddenIds.isEmpty()) {
            return HvpVisibilitySeedPlan(
                provider = trimmedProvider,
                attempted = false,
                hiddenModelIds = hiddenIds,
                addedSeededKeys = emptyList(),
                disabledModelIds = emptyList(),
                state = state,
                summary = null,
            )
        }

        val seeded = state.seeded.toMutableList()
        val disabled = state.disabled.toMutableList()
        val addedSeededKeys = mutableListOf<String>()
        val disabledModelIds = mutableListOf<String>()

        for (entry in entries) {
            if (entry.visibility != HvpVisibility.HIDDEN) continue
            val id = entry.id.trim()
            if (id.isEmpty()) continue
            val key = seededKey(trimmedProvider, id)
            if (seeded.any { hvpAsciiEqualsIgnoreCase(it, key) }) continue
            seeded += key
            addedSeededKeys += key
            if (disabled.none { it.matches(trimmedProvider, id) }) {
                disabled += HvpRuleEntry(trimmedProvider, id)
                disabledModelIds += id
            }
        }

        val displayName = label?.takeIf { it.isNotBlank() } ?: trimmedProvider
        val summary = if (disabledModelIds.isEmpty()) {
            null
        } else {
            buildString {
                append("🧩 ")
                append(displayName)
                append("可见性规则: 默认关闭 ")
                append(disabledModelIds.size)
                append(" 个不可见模型 [")
                append(disabledModelIds.joinToString(", "))
                append(']')
            }
        }

        return HvpVisibilitySeedPlan(
            provider = trimmedProvider,
            attempted = true,
            hiddenModelIds = hiddenIds,
            addedSeededKeys = addedSeededKeys,
            disabledModelIds = disabledModelIds,
            state = HvpRuleState(disabled = disabled, seeded = seeded),
            summary = summary,
        )
    }

    /**
     * Plan every provider in one pass, threading the state so later providers see markers and
     * disables produced by earlier ones. Only providers that actually attempted seeding
     * (non-blank, at least one HIDDEN entry) appear in [HvpBatchSeedResult.plans].
     *
     * Iteration order follows [providers] (use a LinkedHashMap at call sites for stable output).
     */
    fun planAll(
        providers: Map<String, List<HvpCatalogModel>>,
        state: HvpRuleState,
        labelOf: (String) -> String = { it },
    ): HvpBatchSeedResult {
        var current = state
        val plans = mutableListOf<HvpVisibilitySeedPlan>()
        for ((provider, models) in providers) {
            val plan = plan(provider, models, current, labelOf(provider))
            if (plan.attempted) plans += plan
            current = plan.state
        }
        return HvpBatchSeedResult(
            plans = plans,
            state = current,
            summaries = plans.mapNotNull { it.summary },
        )
    }
}

/** ASCII-only case-insensitive equality, matching Rust `eq_ignore_ascii_case`. */
private fun hvpAsciiEqualsIgnoreCase(left: String, right: String): Boolean {
    if (left.length != right.length) return false
    for (index in left.indices) {
        if (hvpAsciiLower(left[index]) != hvpAsciiLower(right[index])) return false
    }
    return true
}

private fun hvpAsciiLower(char: Char): Char =
    if (char in 'A'..'Z') char + ('a' - 'A') else char
