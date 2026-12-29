package dev.agent2api.provider.wasm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Comparator

/**
 * Pure Kotlin port of the declaration parsing/validation half of upstream
 * `core/plugin_host/wasm/desktop_credentials/declarative.rs`
 * (capability `desktop.credentials.declarative.v1`, manifest field `desktop_credentials`).
 *
 * INCLUDED (no filesystem, keyring, database or runtime access; nothing is wired):
 *  - strict schema parse of a `desktop_credentials` declaration into [Declaration], rejecting
 *    unknown fields and wrong JSON types like serde `deny_unknown_fields`;
 *  - semantic validation identical to upstream `Declaration::validate` (limits, identifiers,
 *    relative path rules, sensitive blocklists, SQL identifiers, keyring prefixes);
 *  - the pure helpers that need no runtime context: [contract], glob name matching and
 *    newest-first candidate order ([globCandidates]), dotted JSON field projection
 *    ([projectDottedFields]), source/platform selection ([matchingSources]), SQL SELECT text
 *    ([sqlSelectStatement]) and keyring username matching ([ReadStorage.Keyring.acceptsUsername]).
 *
 * EXCLUDED (runtime context required; mirrored in the report `6095-desktop-credentials.md`):
 *  - `resolve_root` / `resolve_location` (host OS + home/app-data/XDG environment variables);
 *  - `pick_glob_file` directory listing, `symlink_metadata` / `regular()` symlink and ancestor
 *    policy and the 2048-entry scan limit (the runtime must list the directory, refuse a symlink
 *    or non-directory base, refuse more than [MAX_GLOB_SCAN] entries, then walk
 *    [globCandidates] and accept only ordinary non-symlink files);
 *  - `object()` / `database()` file and SQLite I/O (read-only open, query execution, text/blob
 *    [MAX_VALUE_BYTES] filter and base64 fallback), system keyring `read_credential`,
 *    [MAX_FILE_BYTES] and [MAX_KEYRING_BYTES] byte checks;
 *  - `read_source_at` / `read_declaration`: platform detection, source iteration and last-error
 *    semantics, SHA-256 `sourceId` / `sourceRevision`, serialized content [MAX_VALUE_BYTES]
 *    limit, the `desktop_credentials_unavailable` wire error;
 *  - `remote_snapshot` consumption (remote snapshot import in `desktop_credentials.rs`); this
 *    pure layer only parses and preserves the flag because it is part of the schema;
 *  - manifest capability/declaration pairing (`manifest.rs`), host option/capability gating,
 *    Android ABI and any wiring into `WasmPluginHost`.
 *
 * Deliberate differences from upstream (see report): messages are stable English text instead
 * of the upstream Chinese strings, and Rust byte-length checks are reproduced on UTF-8 bytes.
 */
object DeclarativeCredentials {
    const val CAPABILITY = "desktop.credentials.declarative.v1"
    const val CONTRACT_VERSION = 1
    const val MANIFEST_FIELD = "desktop_credentials"
    const val READ_METHOD = "desktop.credentials.read"
    const val REMOTE_SNAPSHOT_FIELD = "remote_snapshot"

    const val MAX_SOURCES = 8
    const val MAX_FIELDS = 32
    const val MAX_SQL_KEYS = 32
    const val MAX_FILE_BYTES = 256 * 1024
    const val MAX_VALUE_BYTES = 256 * 1024
    const val MAX_KEYRING_BYTES = 64 * 1024
    const val MAX_GLOB_SCAN = 2048

    const val MAX_SOURCE_ID_BYTES = 64
    const val MAX_SQL_IDENT_BYTES = 64
    const val MAX_FIELD_PATH_BYTES = 256
    const val MAX_FIELD_SEGMENT_BYTES = 128
    const val MAX_LOCATION_BYTES = 1024
    const val MAX_GLOB_PART_BYTES = 64
    const val MAX_SQL_KEY_BYTES = 256
    const val MAX_KEYRING_TARGET_BYTES = 128
    const val MAX_KEYRING_USERNAME_BYTES = 128

    /** `Root` wire values, in upstream declaration order. */
    val ROOTS: List<String> = listOf("home", "app_data", "local_app_data", "xdg_data_home", "xdg_config_home")

    /** `ReadStorage` `kind` tag values, in upstream declaration order. */
    val STORAGE_KINDS: List<String> = listOf("json_file", "sqlite", "keyring")

    val SUPPORTED_PLATFORMS: List<String> = listOf("windows", "macos", "linux")

    /** Blocked first path segments: system, credential and browser profile directories. */
    val BLOCKED_FIRST_SEGMENTS: List<String> = listOf(
        "microsoft",
        "windows",
        "programs",
        "temp",
        ".ssh",
        ".aws",
        ".azure",
        ".gnupg",
        ".kube",
        ".docker",
        ".npmrc",
        ".netrc",
        ".git-credentials",
        ".agent2api",
        "google",
        "mozilla",
        "brave",
        "edge",
        "chromium",
        "apple",
        "keychains",
    )

    /** Blocked keyring target prefixes (matched after ASCII lowercasing). */
    val BLOCKED_KEYRING_PREFIXES: List<String> = listOf(
        "windowslive",
        "microsoftaccount",
        "legacygeneric:target=git:",
        "git:",
        "agent2api",
        "gh:",
        "github:",
        "aws:",
        "azure:",
    )

    enum class Root(val wireName: String) {
        HOME("home"),
        APP_DATA("app_data"),
        LOCAL_APP_DATA("local_app_data"),
        XDG_DATA_HOME("xdg_data_home"),
        XDG_CONFIG_HOME("xdg_config_home");

        companion object {
            fun fromWire(value: String): Root? = entries.firstOrNull { it.wireName == value }
        }
    }

    data class Location(val root: Root, val path: String)

    /**
     * `file_glob` selector. Only the newest matching file name wins upstream: names are sorted
     * descending and the first ordinary file is read. [matches] is the pure name filter;
     * [globCandidates] returns the ordered candidates a runtime must try.
     */
    data class FileGlob(val prefix: String = "", val suffix: String = "") {
        fun matches(fileName: String): Boolean {
            if (!fileName.startsWith(prefix) || !fileName.endsWith(suffix)) return false
            return utf8Length(fileName) >= utf8Length(prefix) + utf8Length(suffix)
        }
    }

    sealed interface ReadStorage {
        data class JsonFile(
            val location: Location,
            val fields: List<String>,
            val fileGlob: FileGlob? = null,
        ) : ReadStorage

        data class Sqlite(
            val location: Location,
            val table: String,
            val keyColumn: String,
            val valueColumn: String,
            val keys: List<String>,
        ) : ReadStorage

        data class Keyring(
            val target: String,
            val username: String? = null,
        ) : ReadStorage {
            /**
             * Upstream rejects a keyring credential whose actual username differs from the
             * declared one; a missing declared username accepts any. Runtime-only: this helper
             * only compares strings after the runtime has read the credential.
             */
            fun acceptsUsername(actual: String): Boolean = username == null || username == actual
        }
    }

    data class Source(
        val id: String,
        val storage: ReadStorage,
        val platforms: List<String> = emptyList(),
    )

    data class Declaration(
        val version: Long = 1L,
        val sources: List<Source> = emptyList(),
        val remoteSnapshot: Boolean = false,
    )

    /** Result of [parse]: either a schema-valid declaration shape or a schema rejection. */
    sealed interface ParseResult {
        data class Parsed(val declaration: Declaration) : ParseResult
        data class Rejected(val message: String) : ParseResult

        val declarationOrNull: Declaration? get() = (this as? Parsed)?.declaration
        val errorOrNull: String? get() = (this as? Rejected)?.message
    }

    /** Result of [validate] / [parseAndValidate]: first upstream error, or valid. */
    sealed interface ValidationResult {
        data object Valid : ValidationResult
        data class Invalid(val message: String) : ValidationResult

        val isValid: Boolean get() = this is Valid
        val errorOrNull: String? get() = (this as? Invalid)?.message
    }

    /** Upstream `contract()`: capability description exposed to plugins via `init`. */
    fun contract(): JsonObject = buildJsonObject {
        put("capability", CAPABILITY)
        put("version", CONTRACT_VERSION)
        put("manifestField", MANIFEST_FIELD)
        put("method", READ_METHOD)
        put("roots", stringArray(ROOTS))
        put("storageKinds", stringArray(STORAGE_KINDS))
        put("limits", buildJsonObject {
            put("maxSources", MAX_SOURCES)
            put("maxFields", MAX_FIELDS)
            put("maxSqlKeys", MAX_SQL_KEYS)
            put("maxFileBytes", MAX_FILE_BYTES)
            put("maxKeyringBytes", MAX_KEYRING_BYTES)
            put("maxGlobScan", MAX_GLOB_SCAN)
        })
        put("readOnly", true)
        put("symlinksBlocked", true)
        put("remoteSnapshotField", REMOTE_SNAPSHOT_FIELD)
    }

    // ---------------------------------------------------------------------------------------
    // Parsing (serde-equivalent strict shape checks; no semantic validation here)
    // ---------------------------------------------------------------------------------------

    /** Parses declaration text; malformed JSON is a [ParseResult.Rejected]. */
    fun parse(text: String): ParseResult {
        val element: JsonElement = try {
            Json.parseToJsonElement(text)
        } catch (error: Exception) {
            return ParseResult.Rejected("declarative credentials JSON is malformed")
        }
        return parse(element)
    }

    /** Parses an already-decoded JSON element as a `desktop_credentials` declaration. */
    fun parse(element: JsonElement): ParseResult = try {
        ParseResult.Parsed(readDeclaration(element))
    } catch (error: SchemaRejected) {
        ParseResult.Rejected(error.message ?: "declarative credentials declaration is invalid")
    }

    /** Convenience: parse then validate; either failure yields [ValidationResult.Invalid]. */
    fun parseAndValidate(text: String): ValidationResult = when (val parsed = parse(text)) {
        is ParseResult.Rejected -> ValidationResult.Invalid(parsed.message)
        is ParseResult.Parsed -> validate(parsed.declaration)
    }

    private class SchemaRejected(message: String) : Exception(message)

    private fun reject(message: String): Nothing = throw SchemaRejected(message)

    private fun readDeclaration(element: JsonElement): Declaration {
        val what = "declaration"
        val obj = requireObject(element, what)
        rejectUnknownFields(obj, DECLARATION_FIELDS, what)
        val version = readUnsignedInt(obj, "version", what)
        val sourcesElement = requireField(obj, "sources", what)
        val sourcesArray = sourcesElement as? JsonArray ?: reject("declaration.sources must be an array")
        val sources = sourcesArray.mapIndexed { index, item -> readSource(item, index) }
        val remoteSnapshot = readOptionalBoolean(obj, "remote_snapshot", false, what)
        return Declaration(version = version, sources = sources, remoteSnapshot = remoteSnapshot)
    }

    private fun readSource(element: JsonElement, index: Int): Source {
        val what = "declaration.sources[$index]"
        val obj = requireObject(element, what)
        rejectUnknownFields(obj, SOURCE_FIELDS, what)
        val id = requireString(obj, "id", what)
        val platforms = readOptionalStringArray(obj, "platforms", what)
        val storage = readStorage(requireField(obj, "storage", what), "$what.storage")
        return Source(id = id, storage = storage, platforms = platforms)
    }

    private fun readStorage(element: JsonElement, what: String): ReadStorage {
        val obj = requireObject(element, what)
        val kind = requireString(obj, "kind", what)
        return when (kind) {
            "json_file" -> {
                rejectUnknownFields(obj, JSON_FILE_FIELDS, what)
                val location = readLocation(requireField(obj, "location", what), "$what.location")
                val fileGlob = readOptionalFileGlob(obj["file_glob"], "$what.file_glob")
                val fields = requireStringArray(obj, "fields", what)
                ReadStorage.JsonFile(location = location, fields = fields, fileGlob = fileGlob)
            }
            "sqlite" -> {
                rejectUnknownFields(obj, SQLITE_FIELDS, what)
                ReadStorage.Sqlite(
                    location = readLocation(requireField(obj, "location", what), "$what.location"),
                    table = requireString(obj, "table", what),
                    keyColumn = requireString(obj, "key_column", what),
                    valueColumn = requireString(obj, "value_column", what),
                    keys = requireStringArray(obj, "keys", what),
                )
            }
            "keyring" -> {
                rejectUnknownFields(obj, KEYRING_FIELDS, what)
                ReadStorage.Keyring(
                    target = requireString(obj, "target", what),
                    username = readOptionalString(obj, "username", what),
                )
            }
            else -> reject("$what.kind must be one of ${STORAGE_KINDS.joinToString(", ")}")
        }
    }

    private fun readLocation(element: JsonElement, what: String): Location {
        val obj = requireObject(element, what)
        rejectUnknownFields(obj, LOCATION_FIELDS, what)
        val rootText = requireString(obj, "root", what)
        val root = Root.fromWire(rootText) ?: reject("$what.root must be one of ${ROOTS.joinToString(", ")}")
        val path = requireString(obj, "path", what)
        return Location(root = root, path = path)
    }

    private fun readOptionalFileGlob(element: JsonElement?, what: String): FileGlob? {
        if (element == null || element is JsonNull) return null
        val obj = requireObject(element, what)
        rejectUnknownFields(obj, FILE_GLOB_FIELDS, what)
        return FileGlob(
            prefix = readOptionalStringDefault(obj, "prefix", what),
            suffix = readOptionalStringDefault(obj, "suffix", what),
        )
    }

    private fun requireObject(element: JsonElement, what: String): JsonObject =
        element as? JsonObject ?: reject("$what must be a JSON object")

    private fun requireField(obj: JsonObject, field: String, what: String): JsonElement =
        obj[field] ?: reject("$what is missing required field \"$field\"")

    private fun rejectUnknownFields(obj: JsonObject, allowed: Set<String>, what: String) {
        for (key in obj.keys) {
            if (key !in allowed) reject("$what has unknown field \"$key\"")
        }
    }

    private fun readString(element: JsonElement, what: String): String {
        val primitive = element as? JsonPrimitive
        if (primitive == null || !primitive.isString) reject("$what must be a string")
        return primitive.content
    }

    private fun requireString(obj: JsonObject, field: String, what: String): String =
        readString(requireField(obj, field, what), "$what.$field")

    private fun readStringArray(element: JsonElement, what: String): List<String> {
        val array = element as? JsonArray ?: reject("$what must be an array of strings")
        return array.mapIndexed { index, item -> readString(item, "$what[$index]") }
    }

    private fun requireStringArray(obj: JsonObject, field: String, what: String): List<String> =
        readStringArray(requireField(obj, field, what), "$what.$field")

    /** Absent -> empty list; present must be an array of strings (JSON null is rejected). */
    private fun readOptionalStringArray(obj: JsonObject, field: String, what: String): List<String> {
        val element = obj[field] ?: return emptyList()
        return readStringArray(element, "$what.$field")
    }

    /** Absent or JSON null -> null; present must be a string. */
    private fun readOptionalString(obj: JsonObject, field: String, what: String): String? {
        val element = obj[field]
        if (element == null || element is JsonNull) return null
        return readString(element, "$what.$field")
    }

    /** Absent -> default; present must be a string (JSON null is rejected). */
    private fun readOptionalStringDefault(obj: JsonObject, field: String, what: String): String {
        val element = obj[field] ?: return ""
        return readString(element, "$what.$field")
    }

    /** Absent -> default; present must be a JSON boolean (not a string, not null). */
    private fun readOptionalBoolean(
        obj: JsonObject,
        field: String,
        defaultValue: Boolean,
        what: String,
    ): Boolean {
        val element = obj[field] ?: return defaultValue
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive.isString) reject("$what.$field must be a boolean")
        return when (primitive.content) {
            "true" -> true
            "false" -> false
            else -> reject("$what.$field must be a boolean")
        }
    }

    /** u32 by upstream `version: u32`: integers only, 0..4294967295 (range error is a parse error). */
    private fun readUnsignedInt(obj: JsonObject, field: String, what: String): Long {
        val element = requireField(obj, field, what)
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive.isString) reject("$what.$field must be a 32-bit unsigned integer")
        val value = primitive.content.toLongOrNull() ?: reject("$what.$field must be a 32-bit unsigned integer")
        if (value < 0L || value > 0xFFFF_FFFFL) reject("$what.$field must be a 32-bit unsigned integer")
        return value
    }

    // ---------------------------------------------------------------------------------------
    // Semantic validation (upstream `Declaration::validate`)
    // ---------------------------------------------------------------------------------------

    /** Validates a declaration; returns the first upstream-ordered error as invalid. */
    fun validate(declaration: Declaration): ValidationResult {
        if (declaration.version != 1L || declaration.sources.isEmpty() || declaration.sources.size > MAX_SOURCES) {
            return invalid("declarative credentials version must be 1 and source count must be within 1..$MAX_SOURCES")
        }
        val ids = HashSet<String>()
        for (source in declaration.sources) {
            if (!isValidSourceId(source.id) || !ids.add(source.id)) {
                return invalid("declarative credentials source id is invalid or duplicated")
            }
            if (source.platforms.any { it !in SUPPORTED_PLATFORMS }) {
                return invalid("declarative credentials platform must be windows, macos or linux")
            }
            when (val storage = source.storage) {
                is ReadStorage.JsonFile -> {
                    locationPathError(storage.location.path)?.let { return invalid(it) }
                    val glob = storage.fileGlob
                    if (glob != null) {
                        val bothEmpty = glob.prefix.isEmpty() && glob.suffix.isEmpty()
                        if (bothEmpty || !isValidGlobPart(glob.prefix) || !isValidGlobPart(glob.suffix)) {
                            return invalid("declarative credentials file_glob prefix/suffix is invalid")
                        }
                    }
                    if (storage.fields.isEmpty() || storage.fields.size > MAX_FIELDS) {
                        return invalid("declarative credentials JSON fields count must be within 1..$MAX_FIELDS")
                    }
                    if (storage.fields.any { !isValidFieldPath(it) }) {
                        return invalid("declarative credentials JSON field path is invalid")
                    }
                }
                is ReadStorage.Sqlite -> {
                    locationPathError(storage.location.path)?.let { return invalid(it) }
                    if (!isValidSqlIdentifier(storage.table) ||
                        !isValidSqlIdentifier(storage.keyColumn) ||
                        !isValidSqlIdentifier(storage.valueColumn)
                    ) {
                        return invalid("declarative credentials SQLite table/column names must be safe identifiers")
                    }
                    val keyList = storage.keys
                    if (keyList.isEmpty() ||
                        keyList.size > MAX_SQL_KEYS ||
                        keyList.any { it.isEmpty() || utf8Length(it) > MAX_SQL_KEY_BYTES || hasControlChar(it) }
                    ) {
                        return invalid(
                            "declarative credentials SQLite keys count must be within 1..$MAX_SQL_KEYS " +
                                "and contain no control characters",
                        )
                    }
                }
                is ReadStorage.Keyring -> {
                    val target = storage.target
                    if (target.trim().isEmpty() || utf8Length(target) > MAX_KEYRING_TARGET_BYTES || hasControlChar(target)) {
                        return invalid("declarative credentials keyring target is invalid")
                    }
                    if (isBlockedKeyringTarget(target)) {
                        return invalid("declarative credentials keyring target hits the sensitive prefix blocklist")
                    }
                    val username = storage.username
                    if (username != null &&
                        (username.isEmpty() || utf8Length(username) > MAX_KEYRING_USERNAME_BYTES || hasControlChar(username))
                    ) {
                        return invalid("declarative credentials keyring username is invalid")
                    }
                }
            }
        }
        return ValidationResult.Valid
    }

    private fun invalid(message: String): ValidationResult = ValidationResult.Invalid(message)

    // ---------------------------------------------------------------------------------------
    // Pure validation building blocks (mirror upstream private helpers; also used by validate)
    // ---------------------------------------------------------------------------------------

    /** Upstream `valid_source_id`. */
    fun isValidSourceId(id: String): Boolean {
        if (id.isEmpty() || utf8Length(id) > MAX_SOURCE_ID_BYTES) return false
        if (id in RESERVED_SEGMENTS) return false
        return id.all { isAsciiAlphanumeric(it) || it == '-' || it == '_' }
    }

    /** Upstream `valid_sql_ident`: ASCII identifier usable inside double-quoted SQL names. */
    fun isValidSqlIdentifier(name: String): Boolean {
        if (name.isEmpty() || utf8Length(name) > MAX_SQL_IDENT_BYTES) return false
        val first = name[0]
        if (!(isAsciiAlpha(first) || first == '_')) return false
        return name.all { isAsciiAlphanumeric(it) || it == '_' }
    }

    /** Upstream `valid_field_path`: dot-separated, trimmed, non-empty, non-prototype segments. */
    fun isValidFieldPath(path: String): Boolean {
        if (path.isEmpty() || utf8Length(path) > MAX_FIELD_PATH_BYTES || hasControlChar(path)) return false
        return splitPreservingEmpty(path, '.').all { segment ->
            segment.isNotEmpty() &&
                utf8Length(segment) <= MAX_FIELD_SEGMENT_BYTES &&
                segment.trim() == segment &&
                segment !in RESERVED_SEGMENTS
        }
    }

    /** Upstream `valid_glob_part`: one prefix/suffix without separators, wildcards or `..`. */
    fun isValidGlobPart(part: String): Boolean {
        if (utf8Length(part) > MAX_GLOB_PART_BYTES) return false
        if (part.any { it == '/' || it == '\\' || it == '\u0000' || it == '*' || it == '?' }) return false
        if (".." in part) return false
        return !hasControlChar(part)
    }

    /**
     * Upstream `valid_relative_location` for the path part: at least two relative segments, no
     * separators/Windows special characters, safe segments (no `.`/`..`, no trailing dot/space,
     * no reserved device names) and a first segment outside [BLOCKED_FIRST_SEGMENTS].
     * Returns null when safe, otherwise the upstream-ordered English error message.
     */
    fun locationPathError(path: String): String? {
        val illegal = path.any {
            it == '\\' || it == ':' || it == '\u0000' || it == '<' || it == '>' || it == '"' ||
                it == '|' || it == '?' || it == '*' || Character.isISOControl(it)
        }
        if (path.isEmpty() || utf8Length(path) > MAX_LOCATION_BYTES || illegal) {
            return "declarative credentials location path contains illegal characters or is too long"
        }
        val parts = splitPreservingEmpty(path, '/')
        if (parts.size < 2) {
            return "declarative credentials location path needs at least two relative segments"
        }
        for (part in parts) {
            if (part.isEmpty() || part == "." || part == ".." || part.endsWith('.') || part.endsWith(' ')) {
                return "declarative credentials location path contains an unsafe segment"
            }
            val base = asciiUppercase(part.substringBefore('.'))
            if (base in RESERVED_WINDOWS_NAMES) {
                return "declarative credentials location path contains an unsafe segment"
            }
            if ((base.startsWith("COM") || base.startsWith("LPT")) && base.length == 4 && base[3] in '1'..'9') {
                return "declarative credentials location path contains an unsafe segment"
            }
        }
        if (asciiLowercase(parts[0]) in BLOCKED_FIRST_SEGMENTS) {
            return "declarative credentials location path hits the sensitive system/browser directory blocklist"
        }
        return null
    }

    /** True when the ASCII-lowercased target starts with a blocked keyring prefix. */
    fun isBlockedKeyringTarget(target: String): Boolean {
        val lower = asciiLowercase(target)
        return BLOCKED_KEYRING_PREFIXES.any { lower.startsWith(it) }
    }

    // ---------------------------------------------------------------------------------------
    // Pure helpers for the runtime half (ordering/projection/statement; still no I/O)
    // ---------------------------------------------------------------------------------------

    /**
     * Upstream `pick_glob_file` name selection: matching names sorted by descending UTF-8 byte
     * order (Rust `b.file_name().cmp(&a.file_name())` on Unix), so the first candidate is the
     * newest file. Runtime must enforce [MAX_GLOB_SCAN] on the directory entry count and accept
     * a candidate only after [symlink_metadata]/`regular()` checks; it walks this list in order.
     */
    fun globCandidates(entryNames: Iterable<String>, glob: FileGlob): List<String> =
        entryNames.filter { glob.matches(it) }
            .sortedWith(Comparator<String> { left, right -> compareUtf8(right, left) })

    /**
     * Upstream `project_dotted_fields`: copies only the declared dotted fields from [root] into a
     * nested object. Missing paths are skipped; JSON null values are kept; a declared prefix
     * field (`"auth"`) copies the whole subtree, and a later field overwrites an earlier value at
     * the same key exactly like the upstream insert-at-last-segment loop. An empty result means
     * no field was found (upstream caller treats that as unavailable). Pure JSON only.
     */
    fun projectDottedFields(root: JsonObject, fields: List<String>): JsonObject {
        val result = ProjectionNode()
        fieldLoop@ for (field in fields) {
            val segments = splitPreservingEmpty(field, '.')
            var cursor: JsonElement = root
            for (segment in segments) {
                val next = (cursor as? JsonObject)?.get(segment) ?: continue@fieldLoop
                cursor = next
            }
            var target = result
            var blocked = false
            for (index in 0 until segments.size - 1) {
                val segment = segments[index]
                val existing = target.entries[segment]
                if (existing == null) {
                    val created = ProjectionNode()
                    target.entries[segment] = created
                    target = created
                } else if (existing is ProjectionNode) {
                    target = existing
                } else if (existing is JsonObject) {
                    val converted = ProjectionNode.fromJson(existing)
                    target.entries[segment] = converted
                    target = converted
                } else {
                    blocked = true
                    break
                }
            }
            if (blocked) continue@fieldLoop
            target.entries[segments.last()] = cursor
        }
        return result.freeze()
    }

    /**
     * Upstream `read_declaration` source selection order: optional id filter, then sources whose
     * empty platform list or explicit platform list includes [platform]. Runtime tries these in
     * order and uses the last error when none can be read.
     */
    fun matchingSources(declaration: Declaration, sourceId: String? = null, platform: String): List<Source> =
        declaration.sources.filter { source ->
            (sourceId == null || source.id == sourceId) &&
                (source.platforms.isEmpty() || platform in source.platforms)
        }

    /**
     * Upstream SQLite SELECT text (identifiers validated by [isValidSqlIdentifier] first).
     * Runtime must open the database read-only and execute one row per key; this only builds
     * the statement.
     */
    fun sqlSelectStatement(storage: ReadStorage.Sqlite): String =
        "SELECT \"${storage.valueColumn}\" FROM \"${storage.table}\" WHERE \"${storage.keyColumn}\" = ?1"

    private class ProjectionNode {
        val entries: LinkedHashMap<String, Any> = LinkedHashMap()

        fun freeze(): JsonObject = JsonObject(entries.mapValues { (_, value) ->
            when (value) {
                is ProjectionNode -> value.freeze()
                else -> value as JsonElement
            }
        })

        companion object {
            fun fromJson(obj: JsonObject): ProjectionNode {
                val node = ProjectionNode()
                for ((key, value) in obj) {
                    node.entries[key] = if (value is JsonObject) fromJson(value) else value
                }
                return node
            }
        }
    }
}

// -------------------------------------------------------------------------------------------
// File-private helpers (ASCII-only and UTF-8 byte semantics matching Rust `str` / `char`)
// -------------------------------------------------------------------------------------------

private val RESERVED_SEGMENTS: Set<String> = setOf("__proto__", "prototype", "constructor")

private val RESERVED_WINDOWS_NAMES: Set<String> = setOf("CON", "PRN", "AUX", "NUL")

private val DECLARATION_FIELDS: Set<String> = setOf("version", "sources", "remote_snapshot")
private val SOURCE_FIELDS: Set<String> = setOf("id", "platforms", "storage")
private val LOCATION_FIELDS: Set<String> = setOf("root", "path")
private val FILE_GLOB_FIELDS: Set<String> = setOf("prefix", "suffix")
private val JSON_FILE_FIELDS: Set<String> = setOf("kind", "location", "file_glob", "fields")
private val SQLITE_FIELDS: Set<String> = setOf("kind", "location", "table", "key_column", "value_column", "keys")
private val KEYRING_FIELDS: Set<String> = setOf("kind", "target", "username")

private fun stringArray(values: List<String>): JsonArray = JsonArray(values.map { JsonPrimitive(it) })

/** Rust `str::len()` / `String::len()` are UTF-8 byte lengths; Kotlin String.length is UTF-16. */
private fun utf8Length(text: String): Int = text.toByteArray(Charsets.UTF_8).size

/** Rust `char::is_control` is Unicode general category Cc; Kotlin's ISO control check matches it. */
private fun hasControlChar(text: String): Boolean = text.any { Character.isISOControl(it) }

private fun isAsciiAlpha(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z'

private fun isAsciiAlphanumeric(ch: Char): Boolean = isAsciiAlpha(ch) || ch in '0'..'9'

/** Rust `to_ascii_lowercase`: only ASCII capitals change, unlike Unicode lowercasing. */
private fun asciiLowercase(text: String): String = buildString(text.length) {
    for (ch in text) append(if (ch in 'A'..'Z') ch + 32 else ch)
}

/** Rust `to_ascii_uppercase`: only ASCII lowercase letters change. */
private fun asciiUppercase(text: String): String = buildString(text.length) {
    for (ch in text) append(if (ch in 'a'..'z') ch - 32 else ch)
}

/** Rust `str::split(delimiter)`: keeps empty pieces, including trailing and all-empty input. */
private fun splitPreservingEmpty(text: String, delimiter: Char): List<String> {
    val parts = ArrayList<String>()
    var start = 0
    for (index in text.indices) {
        if (text[index] == delimiter) {
            parts.add(text.substring(start, index))
            start = index + 1
        }
    }
    parts.add(text.substring(start))
    return parts
}

/** Unsigned UTF-8 byte-wise lexicographic comparison (Rust `OsStr`/`str` ordering on Unix). */
private fun compareUtf8(left: String, right: String): Int {
    val a = left.toByteArray(Charsets.UTF_8)
    val b = right.toByteArray(Charsets.UTF_8)
    val common = minOf(a.size, b.size)
    for (index in 0 until common) {
        val diff = (a[index].toInt() and 0xFF) - (b[index].toInt() and 0xFF)
        if (diff != 0) return diff
    }
    return a.size - b.size
}
