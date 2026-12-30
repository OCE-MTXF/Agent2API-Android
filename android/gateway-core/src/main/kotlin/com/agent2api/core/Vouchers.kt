package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.Locale

/**
 * 合作福利（partner vouchers）的纯模型与纯计算。
 *
 * 移植自上游 v3.7.6 的两处契约：
 * - `desktop-tauri/ui-shared/checkin-voucher.ts`：类型、`partner:` 提供商 id、
 *   [buildPartnerVoucherItems]、[isSafeVoucherHttps]、[safeVoucherImage]；
 * - `desktop-tauri/src-tauri/server/src/server/api/vouchers.rs`：本来只存在于
 *   HTTP 处理器里的记录解析 / 历史排序 / 旧记录补全 / 领取结果合并 / 客户端 id 逻辑。
 *
 * 本文件不发请求、不写数据库、不依赖 Android / UI。后续接入方负责 SQLite KV 读写、
 * TTL 缓存、eager 限制（64 KiB）与两个 HTTP 路由；这里只保留可单测的规则。
 *
 * 与上游的 Kotlin 适配（行为等价）：
 * - Rust 的 `ClaimedRecord` 原地 `enrich` 改为返回新对象 + `changed` 标志
 *   （[ClaimedRecordEnrichment]），调用方据此决定是否回写 KV；
 * - JS `new URL` 按 WHATWG URL 的特殊协议规则在纯代码里解析（去 C0/空格、去 tab/LF/CR、
 *   反斜杠等同斜杠、百分号主机解码、IDN/全角点归一化、点段路径归一化、端口范围校验），
 *   拒绝畸形 URL、带用户信息的链接与占位符域名；
 * - 排序并列时按 UTF-8 字节序比较 `campaignId`，对齐 Rust `str::cmp`；
 * - 写回 map 仍用 `LinkedHashMap` 保持键的插入位置，对齐 `serde_json::Map::insert`。
 */

/** 上游 `ui-shared/checkin-voucher.ts` 的 `VoucherCampaign`。 */
data class VoucherCampaign(
    val id: String = "",
    val sponsorName: String = "",
    val headline: String = "",
    val description: String = "",
    val inviteUrl: String = "",
    val imageUrl: String = "",
    val imageDarkUrl: String = "",
    val revision: Long = 0L,
) {
    companion object {
        /**
         * 宽松解析展示字段：缺字段 / 非字符串回落到空串，`revision` 缺省为 0。
         * 上游 Rust 对官网 `campaign` 原样透传，未知字段不进入本模型。
         */
        fun fromJson(obj: JsonObject): VoucherCampaign = VoucherCampaign(
            id = obj.stringOrEmpty("id"),
            sponsorName = obj.stringOrEmpty("sponsorName"),
            headline = obj.stringOrEmpty("headline"),
            description = obj.stringOrEmpty("description"),
            inviteUrl = obj.stringOrEmpty("inviteUrl"),
            imageUrl = obj.stringOrEmpty("imageUrl"),
            imageDarkUrl = obj.stringOrEmpty("imageDarkUrl"),
            revision = (obj["revision"] as? JsonPrimitive)
                ?.takeIf { !it.isString && it !is JsonNull }
                ?.longOrNull ?: 0L,
        )
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("sponsorName", sponsorName)
        put("headline", headline)
        put("description", description)
        put("inviteUrl", inviteUrl)
        put("imageUrl", imageUrl)
        put("imageDarkUrl", imageDarkUrl)
        put("revision", revision)
    }
}

/** 上游 `ui-shared/checkin-voucher.ts` 的 `ClaimedRecord`（字段顺序对齐 Rust 序列化）。 */
data class ClaimedRecord(
    val campaignId: String = "",
    val code: String,
    val inviteUrl: String = "",
    val claimedAt: Long = 0L,
    val sponsorName: String = "",
    val headline: String = "",
    val description: String = "",
    val imageUrl: String = "",
    val imageDarkUrl: String = "",
) {
    companion object {
        /**
         * 严格解析单个候选记录，对齐 Rust `serde_json::from_value::<ClaimedRecord>`：
         * `code` / `inviteUrl` 必须是字符串，`claimedAt` 必须是整数；
         * 可选字符串字段缺省为空串，但若显式为 `null` / 非字符串则整条记录无效。
         * 未知字段忽略。
         */
        fun fromJson(obj: JsonObject): ClaimedRecord? {
            val code = obj.requiredString("code") ?: return null
            val inviteUrl = obj.requiredString("inviteUrl") ?: return null
            val claimedAt = (obj["claimedAt"] as? JsonPrimitive)
                ?.let(::strictI64OrNull)
                ?: return null

            fun optional(key: String): String? =
                if (!obj.containsKey(key)) "" else obj.requiredString(key)

            val campaignId = optional("campaignId") ?: return null
            val sponsorName = optional("sponsorName") ?: return null
            val headline = optional("headline") ?: return null
            val description = optional("description") ?: return null
            val imageUrl = optional("imageUrl") ?: return null
            val imageDarkUrl = optional("imageDarkUrl") ?: return null

            return ClaimedRecord(
                campaignId = campaignId,
                code = code,
                inviteUrl = inviteUrl,
                claimedAt = claimedAt,
                sponsorName = sponsorName,
                headline = headline,
                description = description,
                imageUrl = imageUrl,
                imageDarkUrl = imageDarkUrl,
            )
        }
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("campaignId", campaignId)
        put("code", code)
        put("inviteUrl", inviteUrl)
        put("claimedAt", claimedAt)
        put("sponsorName", sponsorName)
        put("headline", headline)
        put("description", description)
        put("imageUrl", imageUrl)
        put("imageDarkUrl", imageDarkUrl)
    }
}

/**
 * `GET /api/vouchers/active` 的应答体（`ui-shared/checkin-voucher.ts` 的
 * `ActiveVoucherPayload`）。Rust 在活动停投 / 官网超时时只返回
 * `{active:false, history}`；活动有效时返回 `campaign` 与 `claimed`（可为 null）。
 */
data class ActiveVoucherPayload(
    val active: Boolean = false,
    val campaign: VoucherCampaign? = null,
    val claimed: ClaimedRecord? = null,
    val history: List<ClaimedRecord> = emptyList(),
) {
    companion object {
        /** 宽松解析：坏掉的 `claimed` / 历史条目被丢弃，未知字段忽略。 */
        fun fromJson(obj: JsonObject): ActiveVoucherPayload = ActiveVoucherPayload(
            active = obj.bool("active") ?: false,
            campaign = (obj["campaign"] as? JsonObject)?.let(VoucherCampaign::fromJson),
            claimed = (obj["claimed"] as? JsonObject)
                ?.let(ClaimedRecord::fromJson),
            history = (obj["history"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonObject)?.let(ClaimedRecord::fromJson) },
        )
    }

    /**
     * 编码为上游 `active` 路由的两种固定形态。
     *
     * 活动：`{active, campaign, claimed, history}`，其中 campaign/claimed 在缺失时也显式为
     * `null`（`vouchers.rs:324,338-343` 的 `json!`）；停投：只有 `{active:false, history}`。
     */
    fun toJson(): JsonObject = buildJsonObject {
        put("active", active)
        if (active) {
            put("campaign", campaign?.toJson() ?: JsonNull)
            put("claimed", claimed?.toJson() ?: JsonNull)
        }
        put("history", buildJsonArray { history.forEach { add(it.toJson()) } })
    }
}

/** `POST /api/vouchers/claim` 转发回来的官网 `data`（字段均可缺省）。 */
data class ClaimVoucherPayload(
    val claimed: Boolean? = null,
    val alreadyClaimed: Boolean? = null,
    val soldOut: Boolean? = null,
    val code: String? = null,
    val campaignId: String? = null,
    val inviteUrl: String? = null,
    val claimedAt: Long? = null,
    val message: String? = null,
) {
    companion object {
        fun fromJson(obj: JsonObject): ClaimVoucherPayload = ClaimVoucherPayload(
            claimed = obj.bool("claimed"),
            alreadyClaimed = obj.bool("alreadyClaimed"),
            soldOut = obj.bool("soldOut"),
            code = obj.str("code"),
            campaignId = obj.str("campaignId"),
            inviteUrl = obj.str("inviteUrl"),
            claimedAt = (obj["claimedAt"] as? JsonPrimitive)?.let(::strictI64OrNull),
            message = obj.str("message"),
        )
    }

    /** 只输出存在的字段；`claimedAt` 由 [mergeClaimVoucher] 的结果覆盖。 */
    fun toJson(): JsonObject = buildJsonObject {
        claimed?.let { put("claimed", it) }
        alreadyClaimed?.let { put("alreadyClaimed", it) }
        soldOut?.let { put("soldOut", it) }
        code?.let { put("code", it) }
        campaignId?.let { put("campaignId", it) }
        inviteUrl?.let { put("inviteUrl", it) }
        claimedAt?.let { put("claimedAt", it) }
        message?.let { put("message", it) }
    }
}

/** 签到中心「福利与任务」的合作福利条目（上游 `PartnerVoucherItem`）。 */
data class PartnerVoucherItem(
    val id: String,
    val sponsorName: String,
    val headline: String,
    val description: String,
    val inviteUrl: String,
    val imageUrl: String,
    val imageDarkUrl: String,
    /** false = 活动已领完 / 已停投，本机领过的码仍保留展示。 */
    val active: Boolean,
    val claimed: ClaimedRecord?,
)

/** 上游 `ui-shared/checkin-voucher.ts` 的 `PARTNER_PROVIDER_PREFIX`。 */
const val PARTNER_PROVIDER_PREFIX: String = "partner:"

/** 官网根地址（上游 `api/vouchers.rs` 的 `WEBSITE_ORIGIN`）。 */
const val VOUCHER_WEBSITE_ORIGIN: String = "https://agent2api.dev"

/** SQLite `kv` 表中的两个键（上游同名）。 */
const val VOUCHER_KV_CLIENT_ID: String = "voucherClientId"
const val VOUCHER_KV_CLAIMED_MAP: String = "voucherClaimedMap"

/** 官网 JSON 应答体上限（上游 `MAX_RESPONSE_BYTES`，接入层负责执行）。 */
const val VOUCHER_MAX_RESPONSE_BYTES: Int = 64 * 1024

/** `GET active` 成功缓存 300 秒、失败 60 秒（上游 [Duration] 常量，接入层执行）。 */
const val VOUCHER_ACTIVE_CACHE_TTL_MS: Long = 300_000L
const val VOUCHER_ACTIVE_ERROR_TTL_MS: Long = 60_000L

private const val DEFAULT_SPONSOR_NAME = "合作福利"
private const val DEFAULT_HEADLINE = "专属兑换码"
private const val DISMISS_STORAGE_PREFIX = "wb:voucher:dismissed:"
private const val CLIENT_ID_PREFIX = "a2a-"
private const val CLIENT_ID_BYTES = 16
private const val MIN_EXISTING_CLIENT_ID_BYTES = 8

private val ASSET_PATH = Regex("""assets/(?:[A-Za-z0-9_-]+/)*[A-Za-z0-9_-]+\.(?:png|jpg|jpeg|webp)\z""")
private val WEBSITE_AD_PATH = Regex("""/(?:ad-assets/[A-Za-z0-9_-]+\.(?:png|jpg|jpeg|webp)|api/media/[a-f0-9-]+\.(?:png|jpg|webp))\z""")
private val CDN_AD_PATH = Regex("""/advertisements/[A-Za-z0-9_-]+\.(?:png|jpg|jpeg|webp)\z""")

/** `partner:<campaignId>`。 */
fun partnerProviderId(campaignId: String): String = "$PARTNER_PROVIDER_PREFIX$campaignId"

/** 是否为合作福利条目的虚拟提供商 id。 */
fun isPartnerProviderId(providerId: String): Boolean = providerId.startsWith(PARTNER_PROVIDER_PREFIX)

/** 从 `partner:<campaignId>` 取回 campaignId；不是合作福利 id 时返回空串。 */
fun extractPartnerCampaignId(providerId: String): String =
    if (isPartnerProviderId(providerId)) providerId.removePrefix(PARTNER_PROVIDER_PREFIX) else ""

/**
 * 把 `/api/vouchers/active` 应答整理成「福利与任务」列表（上游 TS 同名函数）。
 *
 * 规则逐条保留：
 * - 只有 `active == true`、`campaign.id` 非空、`campaign.inviteUrl` 为安全 HTTPS 时，
 *   当前活动才作为第一条展示；否则只展示历史里本机已领的码；
 * - 当前活动的 `claimed` 仅在 `code` 非空时保留：campaignId 缺省补当前活动 id，
 *   邀请链接不安全时回落到活动链接；
 * - 历史条目按出现顺序处理：`code` / `campaignId` / 展示字段 trim，
 *   无 campaignId 时用 `claimed-` + code 前 8 个字符作为 id；同 id 去重（当前活动优先）；
 * - 历史条目邀请链接不安全时清空；`claimed` 保留原始记录，仅覆写 campaignId/code/inviteUrl；
 * - 显示字段缺失时回落「合作福利」「专属兑换码」，图片空串原样交给 UI 的 [safeVoucherImage]。
 */
fun buildPartnerVoucherItems(payload: ActiveVoucherPayload?): List<PartnerVoucherItem> {
    if (payload == null) return emptyList()
    val items = mutableListOf<PartnerVoucherItem>()
    val seen = mutableSetOf<String>()

    val activeCampaign = payload.campaign?.takeIf {
        payload.active && it.id.isNotEmpty() && isSafeVoucherHttps(it.inviteUrl)
    }
    if (activeCampaign != null) {
        val claimed = payload.claimed?.takeIf { it.code.isNotEmpty() }?.let { raw ->
            raw.copy(
                campaignId = raw.campaignId.ifEmpty { activeCampaign.id },
                inviteUrl = if (isSafeVoucherHttps(raw.inviteUrl)) raw.inviteUrl else activeCampaign.inviteUrl,
            )
        }
        seen.add(activeCampaign.id)
        items.add(
            PartnerVoucherItem(
                id = activeCampaign.id,
                sponsorName = activeCampaign.sponsorName.ifEmpty { DEFAULT_SPONSOR_NAME },
                headline = activeCampaign.headline.ifEmpty { DEFAULT_HEADLINE },
                description = activeCampaign.description,
                inviteUrl = activeCampaign.inviteUrl,
                imageUrl = activeCampaign.imageUrl,
                imageDarkUrl = activeCampaign.imageDarkUrl,
                active = true,
                claimed = claimed,
            ),
        )
    }

    for (raw in payload.history) {
        val code = jsTrim(raw.code)
        if (code.isEmpty()) continue
        val id = jsTrim(raw.campaignId).ifEmpty { "claimed-${code.take(8)}" }
        if (!seen.add(id)) continue
        val inviteUrl = if (isSafeVoucherHttps(raw.inviteUrl)) raw.inviteUrl else ""
        items.add(
            PartnerVoucherItem(
                id = id,
                sponsorName = jsTrim(raw.sponsorName).ifEmpty { DEFAULT_SPONSOR_NAME },
                headline = jsTrim(raw.headline).ifEmpty { DEFAULT_HEADLINE },
                description = jsTrim(raw.description),
                inviteUrl = inviteUrl,
                imageUrl = jsTrim(raw.imageUrl),
                imageDarkUrl = jsTrim(raw.imageDarkUrl),
                active = false,
                claimed = raw.copy(campaignId = id, code = code, inviteUrl = inviteUrl),
            ),
        )
    }

    return items
}

/**
 * 合作福利邀请链接是否可交给外部浏览器：必须是 HTTPS 且不带用户名 / 密码。
 * 对齐上游 `isSafeVoucherHttps`（WHATWG `new URL` 会先去掉首尾空白）。
 */
fun isSafeVoucherHttps(value: String): Boolean {
    val url = parseWhatwgUrl(value) ?: return false
    return url.username.isEmpty() && url.password.isEmpty()
}

/**
 * 图片地址白名单（上游 `safeVoucherImage`）：
 * - 打包资源：`assets/.../<name>.png|jpg|jpeg|webp`（只允许 `[A-Za-z0-9_-]` 目录段）；
 * - `https://agent2api.dev`：`/ad-assets/<name>.<ext>`、`/api/media/<hex-hyphen>.png|jpg|webp`；
 * - `https://cdn.agent2api.dev`：`/advertisements/<name>.<ext>`。
 *
 * 其它协议 / 主机 / 带查询串或片段 / 非白名单路径一律返回空串；空前缀去掉首尾空白。
 * 注意：这里只校验地址形状，不下载、不解码。
 */
fun safeVoucherImage(value: String): String {
    val trimmed = jsTrim(value)
    if (trimmed.isEmpty()) return ""
    if (ASSET_PATH.matches(trimmed)) return trimmed
    val url = parseWhatwgUrl(trimmed) ?: return ""
    // JS URL 的 search / hash 对单独一个 `?` / `#` 也是空串，这里同样只拒绝非空值。
    if (url.search.isNotEmpty() || url.hash.isNotEmpty()) return ""
    if (url.port != null) return ""
    val host = url.host
    val path = url.path
    return when (host) {
        "agent2api.dev" -> if (WEBSITE_AD_PATH.matches(path)) trimmed else ""
        "cdn.agent2api.dev" -> if (CDN_AD_PATH.matches(path)) trimmed else ""
        else -> ""
    }
}

/** `wb:voucher:dismissed:<campaignId>`；接入层用本地偏好存储读写 `'1'`。 */
fun voucherDismissStorageKey(campaignId: String): String = "$DISMISS_STORAGE_PREFIX$campaignId"

// ───────────────────── 服务端本地记录规则（api/vouchers.rs） ─────────────────────

/** [enrichRecordFromCampaign] 的结果；`changed == true` 时调用方应回写 KV。 */
data class ClaimedRecordEnrichment(
    val record: ClaimedRecord,
    val changed: Boolean,
)

/**
 * 用当前官网活动补全本机旧领取记录（上游 `enrich_record_from_campaign`）：
 * - campaign.id 为空，或记录已有不同的非空 campaignId 时不补全；
 * - campaignId 为空时补上活动 id；
 * - sponsorName / headline / description / imageUrl / imageDarkUrl：活动侧非空且与现值不同才覆盖；
 * - inviteUrl：仅在记录为空时补上；
 * - 空串字段不会清掉旧值。活动字段先 trim 再比较 / 写入。
 */
fun enrichRecordFromCampaign(record: ClaimedRecord, campaign: VoucherCampaign): ClaimedRecordEnrichment {
    val cid = voucherRustTrim(campaign.id)
    if (cid.isEmpty() || (record.campaignId.isNotEmpty() && record.campaignId != cid)) {
        return ClaimedRecordEnrichment(record, changed = false)
    }
    var changed = false
    var nextCampaignId = record.campaignId
    if (nextCampaignId.isEmpty()) {
        nextCampaignId = cid
        changed = true
    }
    var nextSponsor = record.sponsorName
    val sponsor = voucherRustTrim(campaign.sponsorName)
    if (sponsor.isNotEmpty() && nextSponsor != sponsor) {
        nextSponsor = sponsor
        changed = true
    }
    var nextHeadline = record.headline
    val headline = voucherRustTrim(campaign.headline)
    if (headline.isNotEmpty() && nextHeadline != headline) {
        nextHeadline = headline
        changed = true
    }
    var nextDescription = record.description
    val description = voucherRustTrim(campaign.description)
    if (description.isNotEmpty() && nextDescription != description) {
        nextDescription = description
        changed = true
    }
    var nextImageUrl = record.imageUrl
    val imageUrl = voucherRustTrim(campaign.imageUrl)
    if (imageUrl.isNotEmpty() && nextImageUrl != imageUrl) {
        nextImageUrl = imageUrl
        changed = true
    }
    var nextImageDarkUrl = record.imageDarkUrl
    val imageDarkUrl = voucherRustTrim(campaign.imageDarkUrl)
    if (imageDarkUrl.isNotEmpty() && nextImageDarkUrl != imageDarkUrl) {
        nextImageDarkUrl = imageDarkUrl
        changed = true
    }
    var nextInviteUrl = record.inviteUrl
    val inviteUrl = voucherRustTrim(campaign.inviteUrl)
    if (nextInviteUrl.isEmpty() && inviteUrl.isNotEmpty()) {
        nextInviteUrl = inviteUrl
        changed = true
    }

    if (!changed) return ClaimedRecordEnrichment(record, changed = false)
    return ClaimedRecordEnrichment(
        record.copy(
            campaignId = nextCampaignId,
            sponsorName = nextSponsor,
            headline = nextHeadline,
            description = nextDescription,
            imageUrl = nextImageUrl,
            imageDarkUrl = nextImageDarkUrl,
            inviteUrl = nextInviteUrl,
        ),
        changed = true,
    )
}

/**
 * 解析 KV `voucherClaimedMap` 里的一个记录（上游 `parse_claimed_record`）：
 * 结构不合法、或 trim 后 `code` 为空的条目返回 null（历史中直接丢弃）；
 * `code` 会 trim；记录自身 campaignId 为空白时，用 map key 补上。
 */
fun parseClaimedRecord(campaignId: String, value: JsonElement): ClaimedRecord? {
    val obj = value as? JsonObject ?: return null
    val parsed = ClaimedRecord.fromJson(obj) ?: return null
    val code = voucherRustTrim(parsed.code)
    if (code.isEmpty()) return null
    val nextCampaignId = if (voucherRustTrim(parsed.campaignId).isEmpty()) voucherRustTrim(campaignId) else parsed.campaignId
    return parsed.copy(code = code, campaignId = nextCampaignId)
}

/**
 * 把「campaignId → 记录 JSON」的对象整理成历史列表（上游 `read_claimed_history`）：
 * 损坏 / 空 code 的条目丢弃；按 `claimedAt` 倒序，时间相同按 `campaignId` UTF-8 字节序正序。
 */
fun readClaimedHistoryFromMap(map: Map<String, JsonElement>): List<ClaimedRecord> {
    val items = map.entries.mapNotNull { (cid, value) -> parseClaimedRecord(cid, value) }
    return items.sortedWith { a, b ->
        val byTime = b.claimedAt.compareTo(a.claimedAt)
        if (byTime != 0) byTime else compareUtf8(a.campaignId, b.campaignId)
    }
}

/** 从 KV 的原始 JSON 文本解析 `voucherClaimedMap`；空白 / 损坏 / 非对象一律当作空 map。 */
fun parseVoucherClaimedMap(raw: String?): JsonObject {
    if (raw.isNullOrBlank()) return JsonObject(emptyMap())
    if (!isStrictSerdeJson(raw)) return JsonObject(emptyMap())
    val parsed = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
    return if (parsed == null) JsonObject(emptyMap()) else sortedVoucherObject(parsed)
}

/** 直接从 KV 原始文本得到历史（官网超时 / 停投时仍可离线回看本机已领的码）。 */
fun readClaimedHistoryFromKv(raw: String?): List<ClaimedRecord> =
    readClaimedHistoryFromMap(parseVoucherClaimedMap(raw))

/**
 * 把一条领取记录写回「campaignId → 记录 JSON」map（上游 `save_claimed_record` 的纯部分）。
 * 返回新对象；已有 key 保持原插入位置，新 key 追加到末尾。调用方负责持久化。
 */
fun upsertClaimedRecord(
    map: Map<String, JsonElement>,
    campaignId: String,
    record: ClaimedRecord,
): JsonObject {
    val out = LinkedHashMap<String, JsonElement>(map)
    out[campaignId] = record.toJson()
    return sortedVoucherObject(out)
}

/** 序列化 `voucherClaimedMap` 供 KV 写入。 */
fun encodeVoucherClaimedMap(map: Map<String, JsonElement>): String = sortedVoucherObject(map).toString()

/**
 * 处理一次官网领取成功后的本地合并（上游 `claim` 处理器里 `if claimed { ... }` 的纯部分）。
 *
 * @param requestedCampaignId 请求体里的 campaignId（已由调用方 trim 或由本函数 trim）
 * @param data 官网 `POST /api/vouchers/claim` 返回的 `data` 原始对象
 * @param existing 当前 map 中同一 cid 的旧记录；没有则 null
 * @param cachedCampaign 当前缓存的活动；没有则 null。仅当 id 与 cid 匹配才补全
 * @param nowMs 首次领取时使用的毫秒时间戳
 * @return 需要写入 map 的记录；null 表示这次不应持久化（未领取 / code 空 / cid 空）。
 *   非 null 时，调用方应把响应 `data` 里的 `claimedAt` 覆盖为 `record.claimedAt`
 *   （重复领取保持第一次领取时间；官网返回的其他字段原样透传）。
 */
fun mergeClaimVoucher(
    requestedCampaignId: String,
    data: JsonObject,
    existing: ClaimedRecord?,
    cachedCampaign: VoucherCampaign?,
    nowMs: Long,
): ClaimedRecord? {
    if (data.bool("claimed") != true) return null
    val code = voucherRustTrim(data.str("code").orEmpty())
    val cid = voucherRustTrim(data.str("campaignId") ?: requestedCampaignId)
    if (code.isEmpty() || cid.isEmpty()) return null
    val inviteUrl = voucherRustTrim(data.str("inviteUrl").orEmpty())
    val claimedAt = existing?.claimedAt?.takeIf { it > 0 } ?: nowMs
    val base = ClaimedRecord(
        campaignId = cid,
        code = code,
        inviteUrl = inviteUrl,
        claimedAt = claimedAt,
        sponsorName = existing?.sponsorName.orEmpty(),
        headline = existing?.headline.orEmpty(),
        description = existing?.description.orEmpty(),
        imageUrl = existing?.imageUrl.orEmpty(),
        imageDarkUrl = existing?.imageDarkUrl.orEmpty(),
    )
    return if (cachedCampaign == null) base else enrichRecordFromCampaign(base, cachedCampaign).record
}

// ───────────────────────────── 客户端 id ─────────────────────────────

/**
 * 生成 `a2a-` + 32 位小写十六进制客户端 id（上游 `generate_client_id`）。
 * 默认用 [SecureRandom] 取 16 字节；随机源抛错或长度不是 16 时回落到上游的
 * 「当前毫秒时间戳小端 8 字节 + 8 个 0 字节」。
 */
fun generateVoucherClientId(
    randomBytes: () -> ByteArray = {
        ByteArray(CLIENT_ID_BYTES).also { SecureRandom().nextBytes(it) }
    },
    nowMs: () -> Long = { System.currentTimeMillis() },
): String {
    val bytes = runCatching { randomBytes() }.getOrNull()
        ?.takeIf { it.size == CLIENT_ID_BYTES }
        ?: fallbackVoucherClientBytes(nowMs())
    return formatVoucherClientId(bytes)
}

/** 将 16 字节格式化为 `a2a-<32 lowercase hex>`；供测试 / 读取旧值复用。 */
fun formatVoucherClientId(bytes: ByteArray): String {
    require(bytes.size == CLIENT_ID_BYTES) { "voucher client id 需要 16 字节" }
    val hex = "0123456789abcdef"
    return buildString(CLIENT_ID_PREFIX.length + CLIENT_ID_BYTES * 2) {
        append(CLIENT_ID_PREFIX)
        for (byte in bytes) {
            val value = byte.toInt() and 0xff
            append(hex[value ushr 4])
            append(hex[value and 0x0f])
        }
    }
}

/** 上游随机源失败时的兜底：当前毫秒时间戳小端写入前 8 字节，其余补 0。 */
fun fallbackVoucherClientId(nowMs: Long): String = formatVoucherClientId(fallbackVoucherClientBytes(nowMs))

private fun fallbackVoucherClientBytes(nowMs: Long): ByteArray {
    val bytes = ByteArray(CLIENT_ID_BYTES)
    for (i in 0 until 8) {
        bytes[i] = ((nowMs ushr (8 * i)) and 0xff).toByte()
    }
    return bytes
}

/**
 * 复用本地已有 client id（上游 `ensure_client_id`）：trim 后 UTF-8 字节数至少 8 才复用，
 * 否则生成新的。返回 trim 后的字符串。
 */
fun normalizeVoucherClientId(
    existing: String?,
    generate: () -> String = { generateVoucherClientId() },
): String {
    val trimmed = voucherRustTrim(existing.orEmpty())
    if (trimmed.toByteArray(Charsets.UTF_8).size >= MIN_EXISTING_CLIENT_ID_BYTES) return trimmed
    return generate()
}

// ───────────────────────────── 内部工具 ─────────────────────────────

private fun JsonObject.stringOrEmpty(key: String): String =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

/** 必需字符串字段：缺省、null、数字、对象都返回 null。 */
private fun JsonObject.requiredString(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Rust `str::cmp` 的 UTF-8 字节序比较；字符串长度相同时不能只比 Kotlin Char 顺序。 */
private fun compareUtf8(a: String, b: String): Int {
    val left = a.toByteArray(Charsets.UTF_8)
    val right = b.toByteArray(Charsets.UTF_8)
    val common = minOf(left.size, right.size)
    for (i in 0 until common) {
        val x = left[i].toInt() and 0xff
        val y = right[i].toInt() and 0xff
        if (x != y) return x - y
    }
    return left.size - right.size
}

/** serde_json 的 `i64` 反序列化：只接受十进制整数文本（`-0` 被解析成浮点，故拒绝）。 */
private val STRICT_I64_PATTERN = Regex("-?(?:0|[1-9][0-9]*)")

private fun strictI64OrNull(primitive: JsonPrimitive): Long? {
    if (primitive.isString || primitive is JsonNull) return null
    val content = primitive.content
    if (content == "-0" || !STRICT_I64_PATTERN.matches(content)) return null
    return content.toLongOrNull()
}

/** `serde_json::Map<String, Value>` 是 BTreeMap：解析、写回、序列化都按 UTF-8 字节序排 key。 */
private fun sortedVoucherObject(map: Map<String, JsonElement>): JsonObject {
    val sorted = LinkedHashMap<String, JsonElement>()
    map.entries.sortedWith { a, b -> compareUtf8(a.key, b.key) }.forEach { sorted[it.key] = it.value }
    return JsonObject(sorted)
}

/**
 * Rust `str::trim` 的 Unicode White_Space 集合（与 Kotlin/JS 的 trim 都不同）：
 * 去掉 U+0085、U+00A0 等，但保留 U+001C..U+001F；用于服务端侧移植的字段清洗。
 */
private fun isRustWhitespace(c: Char): Boolean {
    val code = c.code
    return code in 0x0009..0x000D || code == 0x0020 || code == 0x0085 || code == 0x00A0 ||
        code == 0x1680 || code in 0x2000..0x200A || code == 0x2028 || code == 0x2029 ||
        code == 0x202F || code == 0x205F || code == 0x3000
}

private fun voucherRustTrim(value: String): String {
    var start = 0
    var end = value.length
    while (start < end && isRustWhitespace(value[start])) start++
    while (end > start && isRustWhitespace(value[end - 1])) end--
    return if (start == 0 && end == value.length) value else value.substring(start, end)
}

/**
 * ECMAScript `String.prototype.trim`（WhiteSpace + LineTerminator）：
 * 去掉 U+FEFF（BOM），但保留 U+001C..U+001F 与 U+0085；用于 `checkin-voucher.ts` 的视图层移植。
 */
private fun isJsWhitespace(c: Char): Boolean {
    val code = c.code
    return code == 0x0009 || code == 0x000A || code == 0x000B || code == 0x000C || code == 0x000D ||
        code == 0x0020 || code == 0x00A0 || code == 0x1680 || code in 0x2000..0x200A ||
        code == 0x2028 || code == 0x2029 || code == 0x202F || code == 0x205F || code == 0x3000 ||
        code == 0xFEFF
}

private fun jsTrim(value: String): String {
    var start = 0
    var end = value.length
    while (start < end && isJsWhitespace(value[start])) start++
    while (end > start && isJsWhitespace(value[end - 1])) end--
    return if (start == 0 && end == value.length) value else value.substring(start, end)
}

// ───────────────────────────── WHATWG URL（https 特殊协议子集） ─────────────────────────────

private data class WhatwgUrl(
    val username: String,
    val password: String,
    val host: String,
    val port: Int?,
    val path: String,
    val search: String,
    val hash: String,
)

private data class WhatwgAuthority(
    val username: String,
    val password: String,
    val host: String,
    val port: Int?,
)

/**
 * 与浏览器 `new URL(value)` 对齐到安全判定 / origin+pathname 判定所需的程度：
 * 首尾 C0+空格剥离、任意位置 tab/LF/CR 移除、https 特殊协议斜杠/反斜杠归一化、
 * 百分号编码主机解码、IDN（至少保留 Unicode 标签接受）与全角点映射、端口范围、
 * 点段路径归一化与空 search/hash 判定。
 */
private fun parseWhatwgUrl(value: String): WhatwgUrl? {
    var text = trimWhatwgInput(value)
    if (text.isEmpty()) return null
    text = text.filterNot { it == '\t' || it == '\n' || it == '\r' }
    val schemeEnd = text.indexOf(':')
    if (schemeEnd <= 0 || !text.substring(0, schemeEnd).equals("https", ignoreCase = true)) return null
    var rest = text.substring(schemeEnd + 1)
    // 特殊协议在 authority 前可吞掉任意多个 '/' 或 '\\'（含 https:example.com、https:///example.com）。
    while (rest.isNotEmpty() && (rest[0] == '/' || rest[0] == '\\')) rest = rest.substring(1)
    val authorityEnd = rest.indexOfFirst { it == '/' || it == '\\' || it == '?' || it == '#' }
    val authorityText = if (authorityEnd < 0) rest else rest.substring(0, authorityEnd)
    val target = if (authorityEnd < 0) "" else rest.substring(authorityEnd)
    val authority = parseWhatwgAuthority(authorityText) ?: return null
    val (path, search, hash) = splitWhatwgTarget(target)
    return WhatwgUrl(
        username = authority.username,
        password = authority.password,
        host = authority.host,
        port = authority.port,
        path = normalizeWhatwgPath(path),
        search = search,
        hash = hash,
    )
}

/** URL parser 开头的 C0 control or space 剥离（只剥首尾 C0 + ASCII 空格，不碰 U+00A0 等）。 */
private fun trimWhatwgInput(value: String): String {
    var start = 0
    var end = value.length
    while (start < end && value[start].code <= 0x20) start++
    while (end > start && value[end - 1].code <= 0x20) end--
    return if (start == 0 && end == value.length) value else value.substring(start, end)
}

private fun parseWhatwgAuthority(authority: String): WhatwgAuthority? {
    if (authority.isEmpty()) return null
    val at = authority.lastIndexOf('@')
    val userInfo: String
    val hostPort: String
    if (at >= 0) {
        userInfo = authority.substring(0, at)
        hostPort = authority.substring(at + 1)
    } else {
        userInfo = ""
        hostPort = authority
    }
    val userColon = userInfo.indexOf(':')
    val username = if (userColon < 0) userInfo else userInfo.substring(0, userColon)
    val password = if (userColon < 0) "" else userInfo.substring(userColon + 1)
    if (hostPort.isEmpty()) return null

    if (hostPort.startsWith("[")) {
        val close = hostPort.indexOf(']')
        if (close <= 1) return null
        val inner = hostPort.substring(1, close)
        if (!inner.contains(':')) return null
        val tail = hostPort.substring(close + 1)
        val port = when {
            tail.isEmpty() -> null
            tail.startsWith(":") -> {
                val parsed = parseWhatwgPort(tail.substring(1))
                if (parsed == -1) return null
                parsed
            }
            else -> return null
        }
        return WhatwgAuthority(username, password, "[${inner.lowercase(Locale.ROOT)}]", port)
    }

    val colon = hostPort.lastIndexOf(':')
    var hostRaw = hostPort
    var portRaw = ""
    if (colon >= 0) {
        hostRaw = hostPort.substring(0, colon)
        portRaw = hostPort.substring(colon + 1)
    }
    if (hostRaw.contains(':')) return null
    val host = normalizeWhatwgHost(hostRaw) ?: return null
    val port = if (colon >= 0) {
        val parsed = parseWhatwgPort(portRaw)
        if (parsed == -1) return null else parsed
    } else {
        null
    }
    return WhatwgAuthority(username, password, host, port)
}

/** 端口返回 -1 表示非法；空端口 / 默认 443 返回 null（URL 的 port 为空串）。 */
private fun parseWhatwgPort(raw: String): Int? {
    if (raw.isEmpty()) return null
    if (raw.any { it !in '0'..'9' }) return -1
    val port = raw.toIntOrNull() ?: return -1
    if (port !in 0..65535) return -1
    return if (port == 443) null else port
}

private fun normalizeWhatwgHost(rawHost: String): String? {
    if (rawHost.isEmpty()) return null
    val decoded = if (rawHost.contains('%')) decodeWhatwgPercentText(rawHost) else rawHost
    val mapped = decoded
        .replace('\u3002', '.')
        .replace('\uFF0E', '.')
        .replace('\uFF61', '.')
    val host = mapped.lowercase(Locale.ROOT)
    if (host.isEmpty()) return null
    for (c in host) {
        val code = c.code
        if (code <= 0x20 || code == 0x7F) return null
        if (c in "#/?@:[]\\^|<>%") return null
    }
    val core = host.removeSuffix(".")
    if (core.isEmpty() || core.split('.').any { it.isEmpty() }) return null
    return host
}

private fun decodeWhatwgPercentText(raw: String): String {
    val bytes = ByteArrayOutputStream(raw.length)
    var i = 0
    while (i < raw.length) {
        val c = raw[i]
        if (c == '%' && i + 2 < raw.length) {
            val hi = hexDigitValue(raw[i + 1])
            val lo = hexDigitValue(raw[i + 2])
            if (hi >= 0 && lo >= 0) {
                bytes.write((hi shl 4) or lo)
                i += 3
                continue
            }
        }
        bytes.write(c.toString().toByteArray(Charsets.UTF_8))
        i++
    }
    return String(bytes.toByteArray(), Charsets.UTF_8)
}

private fun hexDigitValue(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> -1
}

private fun splitWhatwgTarget(target: String): Triple<String, String, String> {
    val first = target.indexOfFirst { it == '?' || it == '#' }
    if (first < 0) return Triple(target, "", "")
    val path = target.substring(0, first)
    if (target[first] == '#') return Triple(path, "", target.substring(first + 1))
    val queryStart = first + 1
    val hashAt = target.indexOf('#', queryStart)
    val search = if (hashAt < 0) target.substring(queryStart) else target.substring(queryStart, hashAt)
    val hash = if (hashAt < 0) "" else target.substring(hashAt + 1)
    return Triple(path, search, hash)
}

private fun normalizeWhatwgPath(raw: String): String {
    val converted = if (raw.isEmpty()) "/" else raw.replace('\\', '/').let { if (it.startsWith('/')) it else "/$it" }
    val segments = converted.split('/')
    val out = ArrayList<String>(segments.size)
    for ((index, segment) in segments.withIndex()) {
        val lower = segment.lowercase(Locale.ROOT)
        when {
            lower == "." || lower == "%2e" -> if (index == segments.lastIndex) out.add("")
            lower == ".." || lower == ".%2e" || lower == "%2e." || lower == "%2e%2e" -> {
                if (out.isNotEmpty()) out.removeAt(out.lastIndex)
                if (index == segments.lastIndex) out.add("")
            }
            else -> out.add(segment)
        }
    }
    val joined = out.joinToString("/")
    return if (joined.startsWith("/")) joined else "/$joined"
}

// ───────────────────────────── serde_json 严格文本校验 ─────────────────────────────

/**
 * `serde_json::from_str::<Value>` 对整段 KV 文本的严格性：RFC 8259 语法、无前导零 / 加号 /
 * 裸小数、非有限数值拒绝、字符串控制字符与未配对代理项转义拒绝。任一兄弟节点不合法都会使
 * 整张 map 被丢弃（与 kotlinx 的宽松容忍不同）。
 */
private fun isStrictSerdeJson(raw: String): Boolean = StrictSerdeJsonValidator(raw).validate()

private class StrictSerdeJsonValidator(private val text: String) {
    private var index = 0

    fun validate(): Boolean {
        skipWhitespace()
        if (!parseValue()) return false
        skipWhitespace()
        return index == text.length
    }

    private fun skipWhitespace() {
        while (index < text.length && text[index] in " \t\n\r") index++
    }

    private fun parseValue(): Boolean {
        if (index >= text.length) return false
        return when (text[index]) {
            '{' -> parseObject()
            '[' -> parseArray()
            '"' -> parseString()
            't' -> consumeLiteral("true")
            'f' -> consumeLiteral("false")
            'n' -> consumeLiteral("null")
            else -> parseNumber()
        }
    }

    private fun consumeLiteral(literal: String): Boolean {
        if (!text.startsWith(literal, index)) return false
        index += literal.length
        return true
    }

    private fun parseObject(): Boolean {
        index++
        skipWhitespace()
        if (index < text.length && text[index] == '}') {
            index++
            return true
        }
        while (true) {
            skipWhitespace()
            if (index >= text.length || text[index] != '"' || !parseString()) return false
            skipWhitespace()
            if (index >= text.length || text[index] != ':') return false
            index++
            skipWhitespace()
            if (!parseValue()) return false
            skipWhitespace()
            if (index >= text.length) return false
            when (text[index]) {
                ',' -> index++
                '}' -> {
                    index++
                    return true
                }
                else -> return false
            }
        }
    }

    private fun parseArray(): Boolean {
        index++
        skipWhitespace()
        if (index < text.length && text[index] == ']') {
            index++
            return true
        }
        while (true) {
            skipWhitespace()
            if (!parseValue()) return false
            skipWhitespace()
            if (index >= text.length) return false
            when (text[index]) {
                ',' -> index++
                ']' -> {
                    index++
                    return true
                }
                else -> return false
            }
        }
    }

    private fun parseString(): Boolean {
        index++ // opening quote
        while (index < text.length) {
            val c = text[index]
            when {
                c == '"' -> {
                    index++
                    return true
                }
                c.code < 0x20 -> return false
                c == '\\' -> {
                    index++
                    if (index >= text.length) return false
                    when (text[index]) {
                        '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> index++
                        'u' -> {
                            val high = parseHex4(index + 1) ?: return false
                            index += 5
                            if (high in 0xD800..0xDBFF) {
                                if (index + 6 > text.length || text[index] != '\\' || text[index + 1] != 'u') return false
                                val low = parseHex4(index + 2) ?: return false
                                if (low !in 0xDC00..0xDFFF) return false
                                index += 6
                            } else if (high in 0xDC00..0xDFFF) {
                                return false
                            }
                        }
                        else -> return false
                    }
                }
                else -> index++
            }
        }
        return false
    }

    private fun parseNumber(): Boolean {
        val start = index
        if (index < text.length && text[index] == '-') index++
        if (index >= text.length) return false
        when (text[index]) {
            '0' -> {
                index++
                if (index < text.length && text[index] in '0'..'9') return false
            }
            in '1'..'9' -> {
                index++
                while (index < text.length && text[index] in '0'..'9') index++
            }
            else -> return false
        }
        var integerOnly = true
        if (index < text.length && text[index] == '.') {
            integerOnly = false
            index++
            val digitsStart = index
            while (index < text.length && text[index] in '0'..'9') index++
            if (index == digitsStart) return false
        }
        if (index < text.length && (text[index] == 'e' || text[index] == 'E')) {
            integerOnly = false
            index++
            if (index < text.length && (text[index] == '+' || text[index] == '-')) index++
            val digitsStart = index
            while (index < text.length && text[index] in '0'..'9') index++
            if (index == digitsStart) return false
        }
        val token = text.substring(start, index)
        if (integerOnly && token.toLongOrNull() != null) return true
        val asDouble = token.toDoubleOrNull()
        return asDouble != null && asDouble.isFinite()
    }

    private fun parseHex4(at: Int): Int? {
        if (at + 4 > text.length) return null
        var value = 0
        for (i in 0 until 4) {
            val digit = hexDigitValue(text[at + i])
            if (digit < 0) return null
            value = (value shl 4) or digit
        }
        return value
    }

}
