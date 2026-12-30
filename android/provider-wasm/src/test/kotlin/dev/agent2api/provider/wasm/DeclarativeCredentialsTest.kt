package dev.agent2api.provider.wasm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.agent2api.provider.wasm.DeclarativeCredentials.Declaration
import dev.agent2api.provider.wasm.DeclarativeCredentials.FileGlob
import dev.agent2api.provider.wasm.DeclarativeCredentials.Location
import dev.agent2api.provider.wasm.DeclarativeCredentials.ParseResult
import dev.agent2api.provider.wasm.DeclarativeCredentials.ReadStorage
import dev.agent2api.provider.wasm.DeclarativeCredentials.Root
import dev.agent2api.provider.wasm.DeclarativeCredentials.Source
import dev.agent2api.provider.wasm.DeclarativeCredentials.ValidationResult

/**
 * Pure tests for the declarative desktop-credentials schema port
 * (upstream `declarative.rs` parsing/validation half). No filesystem, keyring or
 * SQLite access; the symlink/scan policy is contract-level only (runtime excluded).
 */
class DeclarativeCredentialsTest {

    // ---------------------------------------------------------------------------------
    // Fixtures
    // ---------------------------------------------------------------------------------

    /** Mirrors the shape of the upstream `read_declaration_ok` fixture. */
    private val validJson = """
        {
          "version": 1,
          "remote_snapshot": true,
          "sources": [
            {
              "id": "main-json",
              "storage": {
                "kind": "json_file",
                "location": {"root": "home", "path": ".mytool/auth"},
                "file_glob": {"prefix": "session-", "suffix": ".json"},
                "fields": ["auth.accessToken", "account.email"]
              }
            },
            {
              "id": "main-db",
              "storage": {
                "kind": "sqlite",
                "location": {"root": "app_data", "path": "mytool/state.sqlite"},
                "table": "kv_store",
                "key_column": "k",
                "value_column": "v",
                "keys": ["token"]
              }
            },
            {
              "id": "main-keyring",
              "platforms": ["windows"],
              "storage": {
                "kind": "keyring",
                "target": "mytool:oauth",
                "username": "default"
              }
            }
          ]
        }
    """.trimIndent()

    private fun parseJsonObject(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    private fun location(path: String, root: Root = Root.HOME) = Location(root, path)

    private fun jsonStorage(
        path: String = ".mytool/auth",
        root: Root = Root.HOME,
        fields: List<String> = listOf("token"),
        glob: FileGlob? = null,
    ) = ReadStorage.JsonFile(location(path, root), fields, glob)

    private fun sqliteStorage(
        path: String = "mytool/state.sqlite",
        root: Root = Root.APP_DATA,
        table: String = "kv_store",
        keys: List<String> = listOf("token"),
    ) = ReadStorage.Sqlite(location(path, root), table, "k", "v", keys)

    private fun keyringStorage(
        target: String = "mytool:oauth",
        username: String? = "default",
    ) = ReadStorage.Keyring(target, username)

    private fun jsonSource(
        id: String = "main-json",
        platforms: List<String> = emptyList(),
        storage: ReadStorage = jsonStorage(),
        fields: List<String> = listOf("token"),
        glob: FileGlob? = null,
    ) = Source(
        id,
        (storage as? ReadStorage.JsonFile)?.copy(fields = fields, fileGlob = glob ?: storage.fileGlob) ?: storage,
        platforms,
    )

    private fun validated(sources: List<Source>): ValidationResult =
        DeclarativeCredentials.validate(Declaration(sources = sources))

    private fun assertValid(result: ValidationResult) {
        assertTrue("expected valid, got: ${result.errorOrNull ?: result}", result.isValid)
    }

    private fun assertInvalid(result: ValidationResult): String {
        assertTrue("expected invalid, got: $result", !result.isValid)
        return result.errorOrNull!!
    }

    private fun parsed(json: String): Declaration {
        val result = DeclarativeCredentials.parse(json)
        assertTrue("expected parsed, got: $result", result is ParseResult.Parsed)
        return (result as ParseResult.Parsed).declaration
    }

    private fun rejected(json: String): String {
        val result = DeclarativeCredentials.parse(json)
        assertTrue("expected rejected, got: $result", result is ParseResult.Rejected)
        return (result as ParseResult.Rejected).message
    }

    private fun declarationText(sourcesJson: String, extra: String = ""): String =
        """{"version":1,"sources":[$sourcesJson]$extra}"""

    private fun sourceText(
        id: String = "main-json",
        platforms: String? = null,
        storageJson: String,
    ): String {
        val platformPart = if (platforms == null) "" else ""","platforms":[$platforms]"""
        return """{"id":"$id"$platformPart,"storage":$storageJson}"""
    }

    private fun jsonFileStorageText(
        path: String = ".mytool/auth",
        root: String = "home",
        glob: String? = null,
        fields: String = "\"token\"",
    ): String {
        val globPart = if (glob == null) "" else ""","file_glob":$glob"""
        return """{"kind":"json_file","location":{"root":"$root","path":"$path"}$globPart,"fields":[$fields]}"""
    }

    private fun sqliteStorageText(
        path: String = "mytool/state.sqlite",
        table: String = "kv_store",
        keys: String = "\"token\"",
    ): String =
        """{"kind":"sqlite","location":{"root":"app_data","path":"$path"},"table":"$table",""" +
            """"key_column":"k","value_column":"v","keys":[$keys]}"""

    private fun keyringStorageText(target: String = "mytool:oauth", username: String? = "\"default\""): String {
        val userPart = if (username == null) "" else ""","username":$username"""
        return """{"kind":"keyring","target":"$target"$userPart}"""
    }

    // ---------------------------------------------------------------------------------
    // Schema parse: valid shapes, defaults, optional fields
    // ---------------------------------------------------------------------------------

    @Test
    fun parsesValidDeclarationAndValidates() {
        val declaration = parsed(validJson)
        assertEquals(1L, declaration.version)
        assertTrue(declaration.remoteSnapshot)
        assertEquals(3, declaration.sources.size)
        assertEquals(listOf("main-json", "main-db", "main-keyring"), declaration.sources.map { it.id })

        val first = declaration.sources[0].storage as ReadStorage.JsonFile
        assertEquals(Root.HOME, first.location.root)
        assertEquals(".mytool/auth", first.location.path)
        assertEquals(FileGlob("session-", ".json"), first.fileGlob)
        assertEquals(listOf("auth.accessToken", "account.email"), first.fields)

        val second = declaration.sources[1].storage as ReadStorage.Sqlite
        assertEquals(Root.APP_DATA, second.location.root)
        assertEquals("kv_store", second.table)
        assertEquals("k", second.keyColumn)
        assertEquals("v", second.valueColumn)
        assertEquals(listOf("token"), second.keys)

        val third = declaration.sources[2]
        assertEquals(listOf("windows"), third.platforms)
        assertEquals(ReadStorage.Keyring("mytool:oauth", "default"), third.storage)

        assertValid(DeclarativeCredentials.validate(declaration))
        assertValid(DeclarativeCredentials.parseAndValidate(validJson))
    }

    @Test
    fun optionalFieldsDefaultWhenAbsentOrExplicitlyNull() {
        val text = declarationText(
            sourceText(storageJson = jsonFileStorageText()) + "," +
                sourceText(
                    id = "b",
                    storageJson = """{"kind":"sqlite","location":{"root":"app_data","path":"x/y.db"},""" +
                        """"table":"t","key_column":"k","value_column":"v","keys":["key"]}""",
                ) + "," +
                sourceText(id = "c", storageJson = keyringStorageText(username = null)),
        )
        val declaration = parsed(text)
        assertFalse(declaration.remoteSnapshot)
        assertEquals(emptyList<String>(), declaration.sources[0].platforms)
        assertNull((declaration.sources[0].storage as ReadStorage.JsonFile).fileGlob)
        assertNull((declaration.sources[2].storage as ReadStorage.Keyring).username)

        // Defaults applied to glob parts when the object is present but omits them.
        val globbed = parsed(
            declarationText(
                sourceText(storageJson = jsonFileStorageText(glob = """{"prefix":"pre-"}""")),
            ),
        )
        assertEquals(FileGlob("pre-", ""), (globbed.sources[0].storage as ReadStorage.JsonFile).fileGlob)
    }

    @Test
    fun contractMatchesUpstreamShape() {
        val contract = DeclarativeCredentials.contract()
        assertEquals(
            "desktop.credentials.declarative.v1",
            contract["capability"]!!.toString().trim('"'),
        )
        assertEquals("desktop_credentials", contract["manifestField"]!!.toString().trim('"'))
        assertEquals("desktop.credentials.read", contract["method"]!!.toString().trim('"'))
        assertEquals("remote_snapshot", contract["remoteSnapshotField"]!!.toString().trim('"'))
        assertEquals(true, contract["readOnly"]!!.toString().toBooleanStrict())
        // Symlink policy is enforced by the runtime; the contract advertises it as blocked.
        assertEquals(true, contract["symlinksBlocked"]!!.toString().toBooleanStrict())
        val roots = contract["roots"]!!.toString()
        DeclarativeCredentials.ROOTS.forEach { root -> assertTrue("missing root $root", root in roots) }
        val kinds = contract["storageKinds"]!!.toString()
        DeclarativeCredentials.STORAGE_KINDS.forEach { kind -> assertTrue("missing kind $kind", kind in kinds) }
        val limits = contract["limits"]!!.toString()
        assertEquals(8, DeclarativeCredentials.MAX_SOURCES)
        assertEquals(32, DeclarativeCredentials.MAX_FIELDS)
        assertEquals(32, DeclarativeCredentials.MAX_SQL_KEYS)
        assertEquals(262144, DeclarativeCredentials.MAX_FILE_BYTES)
        assertEquals(65536, DeclarativeCredentials.MAX_KEYRING_BYTES)
        assertEquals(2048, DeclarativeCredentials.MAX_GLOB_SCAN)
        listOf("maxSources", "maxFields", "maxSqlKeys", "maxFileBytes", "maxKeyringBytes", "maxGlobScan")
            .forEach { limit -> assertTrue("missing limit $limit", limit in limits) }
    }

    // ---------------------------------------------------------------------------------
    // Schema parse: rejections
    // ---------------------------------------------------------------------------------

    @Test
    fun rejectsUnknownFieldsAtEveryLevel() {
        val declarationExtra = """{"version":1,"sources":[],"x":1}"""
        val sourceExtra = declarationText(
            sourceText(storageJson = jsonFileStorageText()).removeSuffix("}") + ""","extra":1}""",
        )
        val platformsExtra = declarationText(
            sourceText(platforms = "\"windows\"", storageJson = jsonFileStorageText()).removeSuffix("}") +
                ""","extra":1}""",
        )
        val jsonFileExtra = declarationText(
            sourceText(storageJson = jsonFileStorageText().removeSuffix("}") + ""","extra":1}"""),
        )
        val sqliteExtra = declarationText(
            sourceText(id = "a", storageJson = sqliteStorageText().removeSuffix("}") + ""","extra":1}"""),
        )
        val keyringExtra = declarationText(
            sourceText(id = "a", storageJson = keyringStorageText().removeSuffix("}") + ""","extra":1}"""),
        )
        val locationExtra = declarationText(
            sourceText(
                storageJson = """{"kind":"json_file","location":{"root":"home","path":"a/b","extra":1},""" +
                    """"fields":["f"]}""",
            ),
        )
        val globExtra = declarationText(
            sourceText(storageJson = jsonFileStorageText(glob = """{"prefix":"p","suffix":".x","extra":1}""")),
        )
        listOf(
            declarationExtra,
            sourceExtra,
            platformsExtra,
            jsonFileExtra,
            sqliteExtra,
            keyringExtra,
            locationExtra,
            globExtra,
        ).forEach { text ->
            val message = rejected(text)
            assertTrue("unknown field not rejected: $text", message.contains("unknown field"))
        }
    }

    @Test
    fun rejectsUnknownStorageKind() {
        val text = declarationText(
            sourceText(
                storageJson = """{"kind":"registry","location":{"root":"home","path":"a/b"},"fields":["f"]}""",
            ),
        )
        assertTrue(rejected(text).contains("kind must be one of"))
    }

    @Test
    fun rejectsMissingRequiredFields() {
        val cases = listOf(
            """{"sources":[]}""", // no version
            """{"version":1}""", // no sources
            declarationText("""{"storage":${jsonFileStorageText()}}"""), // no id
            declarationText("""{"id":"a"}"""), // no storage
            declarationText(
                sourceText(storageJson = """{"kind":"json_file","fields":["f"]}"""),
            ), // no location
            declarationText(
                sourceText(storageJson = """{"kind":"json_file","location":{"path":"a/b"},"fields":["f"]}"""),
            ), // no root
            declarationText(
                sourceText(storageJson = """{"kind":"json_file","location":{"root":"home"},"fields":["f"]}"""),
            ), // no path
            declarationText(
                sourceText(storageJson = """{"kind":"json_file","location":{"root":"home","path":"a/b"}}"""),
            ), // no fields
            declarationText(
                sourceText(
                    storageJson = """{"kind":"sqlite","location":{"root":"home","path":"a/b"},""" +
                        """"key_column":"k","value_column":"v","keys":["x"]}""",
                ),
            ), // no table
            declarationText(
                sourceText(
                    storageJson = """{"kind":"sqlite","location":{"root":"home","path":"a/b"},""" +
                        """"table":"t","value_column":"v","keys":["x"]}""",
                ),
            ), // no key_column
            declarationText(
                sourceText(
                    storageJson = """{"kind":"sqlite","location":{"root":"home","path":"a/b"},""" +
                        """"table":"t","key_column":"k","keys":["x"]}""",
                ),
            ), // no value_column
            declarationText(
                sourceText(
                    storageJson = """{"kind":"sqlite","location":{"root":"home","path":"a/b"},""" +
                        """"table":"t","key_column":"k","value_column":"v"}""",
                ),
            ), // no keys
            declarationText(sourceText(storageJson = """{"kind":"keyring","username":"u"}""")), // no target
        )
        cases.forEach { text ->
            assertTrue("missing field not rejected: $text", rejected(text).contains("missing required field"))
        }
    }

    @Test
    fun rejectsWrongJsonTypes() {
        val cases = listOf(
            """{"version":"1","sources":[]}""", // string version
            """{"version":1.5,"sources":[]}""", // fractional version
            """{"version":-1,"sources":[]}""", // negative
            """{"version":4294967296,"sources":[]}""", // over u32
            """{"version":1,"sources":{}}""", // sources not an array
            """{"version":1,"sources":[],"remote_snapshot":"true"}""", // string boolean
            """{"version":1,"sources":[],"remote_snapshot":null}""", // null boolean
            declarationText("""{"id":"main-json","platforms":"windows","storage":${jsonFileStorageText()}}"""),
            declarationText(sourceText(platforms = "1", storageJson = jsonFileStorageText())),
            declarationText(sourceText(storageJson = jsonFileStorageText(fields = "1"))),
            declarationText(sourceText(storageJson = jsonFileStorageText(fields = "null"))),
            declarationText(sourceText(storageJson = jsonFileStorageText(glob = "\"session-\""))),
            declarationText(sourceText(storageJson = jsonFileStorageText(root = "Home"))),
            declarationText(
                sourceText(
                    storageJson = """{"kind":"json_file","location":{"root":"home","path":3},"fields":["f"]}""",
                ),
            ),
            declarationText(
                sourceText(
                    storageJson = """{"kind":1,"location":{"root":"home","path":"a/b"},"fields":["f"]}""",
                ),
            ),
        )
        cases.forEach { text ->
            assertTrue("wrong type not rejected: $text", rejected(text).isNotEmpty())
        }
    }

    @Test
    fun versionAcceptsFullU32RangeThenFailsSemantics() {
        // serde u32 parse boundary: 4294967295 parses; validation rejects (version != 1).
        val declaration = parsed(
            """{"version":4294967295,"sources":[{"id":"a","storage":${jsonFileStorageText()}}]}""",
        )
        assertEquals(4294967295L, declaration.version)
        assertTrue(assertInvalid(DeclarativeCredentials.validate(declaration)).contains("version must be 1"))
    }

    @Test
    fun rejectsMalformedJson() {
        listOf("not json", "{", "", "[]").forEach { text ->
            val message = rejected(text)
            assertTrue("malformed JSON not rejected: '$text'", message.isNotEmpty())
        }
    }

    // ---------------------------------------------------------------------------------
    // Semantic validation: version, source count, ids, platforms
    // ---------------------------------------------------------------------------------

    @Test
    fun validatesVersionAndSourceCountBoundaries() {
        assertValid(validated(listOf(jsonSource())))
        assertInvalid(DeclarativeCredentials.validate(Declaration(version = 0, sources = listOf(jsonSource()))))
        assertInvalid(DeclarativeCredentials.validate(Declaration(version = 2, sources = listOf(jsonSource()))))
        assertInvalid(DeclarativeCredentials.validate(Declaration(sources = emptyList())))

        val eight = (0 until 8).map { index -> jsonSource(id = "src-$index") }
        assertValid(validated(eight))
        val nine = eight + jsonSource(id = "src-8")
        val message = assertInvalid(validated(nine))
        assertTrue(message.contains("within 1..8"))
    }

    @Test
    fun validatesSourceIds() {
        listOf("main-json", "a_b", "A1", "x-y_z", "a".repeat(64)).forEach { id ->
            assertValid(validated(listOf(jsonSource(id = id))))
        }
        listOf(
            "", // empty
            "a".repeat(65), // 65 bytes
            "a b", // space
            "a.b", // dot
            "a/b", // separator
            "\u4e2d\u6587", // non-ASCII bytes
            "__proto__",
            "prototype",
            "constructor",
        ).forEach { id ->
            val message = assertInvalid(validated(listOf(jsonSource(id = id))))
            assertTrue(message.contains("id"))
        }
        // Duplicates rejected; case-distinct ids are distinct upstream.
        assertInvalid(validated(listOf(jsonSource(id = "dup"), jsonSource(id = "dup"))))
        assertValid(validated(listOf(jsonSource(id = "A"), jsonSource(id = "a"))))
    }

    @Test
    fun validatesPlatforms() {
        assertValid(validated(listOf(jsonSource(platforms = emptyList()))))
        DeclarativeCredentials.SUPPORTED_PLATFORMS.forEach { platform ->
            assertValid(validated(listOf(jsonSource(platforms = listOf(platform)))))
        }
        assertValid(validated(listOf(jsonSource(platforms = listOf("windows", "macos", "linux")))))
        // Upstream validate tolerates duplicate entries; selection logic is unaffected.
        assertValid(validated(listOf(jsonSource(platforms = listOf("windows", "windows")))))
        listOf("android", "Windows", "", "win32", "ios").forEach { platform ->
            val message = assertInvalid(validated(listOf(jsonSource(platforms = listOf(platform)))))
            assertTrue(message.contains("platform"))
        }
    }

    // ---------------------------------------------------------------------------------
    // Semantic validation: location paths (upstream `valid_relative_location`)
    // ---------------------------------------------------------------------------------

    @Test
    fun locationPathsMirrorUpstreamValidAndInvalidCases() {
        listOf(
            ".mytool/auth",
            ".config/Google/Chrome", // blocked names only apply to the first segment
            "a/b/c/d/e",
            ".hidden/file",
            "mytool/tool.name",
            "mytool/COM10/x", // device names need exact 4-char COM/LPT + 1..9
            "mytool/COM0/x",
        ).forEach { path ->
            assertNull("path should be safe: $path", DeclarativeCredentials.locationPathError(path))
        }
        // "Google/..." as the FIRST segment hits the browser blocklist despite the safe inner shape.
        assertTrue(
            DeclarativeCredentials.locationPathError("Google/Chrome/Login Data")!!.contains("blocklist"),
        )
        assertInvalid(validated(listOf(jsonSource(storage = jsonStorage(path = "Google/Chrome/Login Data")))))

        // Upstream invalid paths: depth, blocklist, dot segments, trailing dot/space.
        listOf(
            "onlyone",
            ".ssh/id_rsa",
            ".aws/credentials",
            ".agent2api/agent2api.db",
            "mytool/../secret.json",
            "mytool/tool.",
            "mytool/tool ",
            "mytool//x",
            "mytool/./x",
            "mytool/x/..",
        ).forEach { path ->
            val error = DeclarativeCredentials.locationPathError(path)
            assertTrue("path should be unsafe: $path", error != null)
            assertInvalid(validated(listOf(jsonSource(storage = jsonStorage(path = path)))))
        }

        // Illegal characters (mirrors the upstream bad-char list).
        listOf(
            "mytool\\x",
            "mytool/C:x",
            "mytool/a*b",
            "mytool/a?b",
            "mytool/a|b",
            "mytool/a<b",
            "mytool/a>b",
            "mytool/a\"b",
            "mytool/a\u0001b",
        ).forEach { path ->
            val error = DeclarativeCredentials.locationPathError(path)
            assertTrue("illegal chars not rejected: $path", error!!.contains("illegal characters"))
        }

        // Windows device names as segments.
        listOf("mytool/CON", "mytool/NUL.txt", "mytool/COM1", "mytool/LPT9", "mytool/AUX.x", "mytool/PRN")
            .forEach { path ->
                val error = DeclarativeCredentials.locationPathError(path)
                assertTrue("device name not rejected: $path", error!!.contains("unsafe segment"))
            }

        // Length boundary: 1024 bytes ok, 1025 bytes rejected.
        assertNull(DeclarativeCredentials.locationPathError("dir/" + "a".repeat(1020)))
        assertTrue(
            DeclarativeCredentials.locationPathError("dir/" + "a".repeat(1021))!!.contains("too long"),
        )
    }

    @Test
    fun everyBlockedFirstSegmentIsRejectedCaseInsensitively() {
        DeclarativeCredentials.BLOCKED_FIRST_SEGMENTS.forEach { segment ->
            val error = DeclarativeCredentials.locationPathError("$segment/data.json")
            assertTrue("blocked segment not rejected: $segment", error != null && error.contains("blocklist"))
            val upper = DeclarativeCredentials.locationPathError("${segment.uppercase()}/data.json")
            assertTrue("blocked segment (upper) not rejected: $segment", upper != null && upper.contains("blocklist"))
            // Not blocked when not the first segment.
            assertNull(
                "segment should be safe deeper: $segment",
                DeclarativeCredentials.locationPathError("mytool/$segment"),
            )
        }
        assertEquals(21, DeclarativeCredentials.BLOCKED_FIRST_SEGMENTS.size)
    }

    // ---------------------------------------------------------------------------------
    // Semantic validation: JSON fields, glob, SQLite, keyring
    // ---------------------------------------------------------------------------------

    @Test
    fun validatesFieldPaths() {
        listOf("auth.accessToken", "a", "a.b.c.d", "a".repeat(128)).forEach { field ->
            assertValid(validated(listOf(jsonSource(fields = listOf(field)))))
        }

        // Count boundary: 32 ok, 33 rejected.
        val fields32 = (0 until 32).map { index -> "field$index" }
        assertValid(validated(listOf(jsonSource(fields = fields32))))
        val countMessage = assertInvalid(validated(listOf(jsonSource(fields = fields32 + "field32"))))
        assertTrue(countMessage.contains("count"))

        listOf(
            "", // empty
            "a..b", // empty middle segment
            ".a", // leading dot
            "a.", // trailing dot
            " a.b", // leading whitespace segment
            "a .b", // trailing whitespace segment
            "a.b ", // trailing whitespace on the last segment
            "a\u0001b", // control char
            "a.__proto__",
            "a.prototype",
            "a.constructor",
            "a".repeat(129), // segment over 128 bytes
            "a".repeat(257), // total over 256 bytes
        ).forEach { field ->
            val message = assertInvalid(validated(listOf(jsonSource(fields = listOf(field)))))
            assertTrue(message.contains("field path"))
        }
        // Total-length boundary: 256 bytes ok, 257 rejected (covered above at 257).
        assertValid(validated(listOf(jsonSource(fields = listOf("a".repeat(127) + "." + "a".repeat(128))))))
    }

    @Test
    fun fileGlobValidationAndMatching() {
        // Both parts empty is invalid; either alone is valid.
        assertTrue(
            assertInvalid(validated(listOf(jsonSource(glob = FileGlob())))).contains("file_glob"),
        )
        assertValid(validated(listOf(jsonSource(glob = FileGlob("session-", "")))))
        assertValid(validated(listOf(jsonSource(glob = FileGlob("", ".json")))))
        assertValid(validated(listOf(jsonSource(glob = FileGlob("p".repeat(64), "")))))
        listOf(
            "p".repeat(65), // too long
            "a/b",
            "a\\b",
            "a*b",
            "a?b",
            "a..b",
            "a\u0000b",
        ).forEach { part ->
            val message = assertInvalid(validated(listOf(jsonSource(glob = FileGlob(part, ".json")))))
            assertTrue(message.contains("file_glob"))
        }

        // Matching semantics from the upstream pick_glob_file tests.
        val glob = FileGlob("session-", ".json")
        assertTrue(glob.matches("session-001.json"))
        assertFalse(glob.matches("session-001.txt"))
        assertFalse(glob.matches("other-session-001.json"))
        assertFalse(glob.matches("session-001"))
        assertTrue(glob.matches("session-.json"))
        val overlap = FileGlob("ab", "bc")
        assertFalse(overlap.matches("abc"))
        assertTrue(overlap.matches("abbc"))
        assertTrue(overlap.matches("abcbc"))
        assertTrue(FileGlob().matches("anything"))
    }

    @Test
    fun globCandidatesSortedNewestFirstByUtf8Bytes() {
        val glob = FileGlob("session-", ".json")
        val names = listOf(
            "Session-B.json", // case-sensitive: not a candidate
            "session-001.json",
            "session-002.json",
            "session-ABC.json",
            "session-abc.json",
            "session-10.json",
            "session-2.json",
            "session-A.json",
            "unrelated.txt",
        )
        // Descending raw byte order: "abc" > "ABC" > "A" > "2" > "10" > "002" > "001".
        assertEquals(
            listOf(
                "session-abc.json",
                "session-ABC.json",
                "session-A.json",
                "session-2.json",
                "session-10.json",
                "session-002.json",
                "session-001.json",
            ),
            DeclarativeCredentials.globCandidates(names, glob),
        )
        assertEquals(emptyList<String>(), DeclarativeCredentials.globCandidates(listOf("x.json"), glob))
    }

    @Test
    fun validatesSqliteSources() {
        assertValid(validated(listOf(jsonSource(storage = sqliteStorage()))))
        listOf("", "kv; DROP TABLE x", "1kv", "k-v", "k v", "k\"v", "k".repeat(65)).forEach { ident ->
            val message = assertInvalid(
                validated(listOf(jsonSource(storage = sqliteStorage(table = ident)))),
            )
            assertTrue(message.contains("SQLite"))
        }
        // Identifier boundary: 64 bytes ok.
        assertValid(validated(listOf(jsonSource(storage = sqliteStorage(table = "t".repeat(64))))))

        // Key list: 0 invalid, 32 ok, 33 invalid; each key <= 256 bytes, no control chars.
        val emptyKeysMessage =
            assertInvalid(validated(listOf(jsonSource(storage = sqliteStorage(keys = emptyList())))))
        assertTrue(emptyKeysMessage.contains("SQLite keys"))
        val keys32 = (0 until 32).map { index -> "key$index" }
        assertValid(validated(listOf(jsonSource(storage = sqliteStorage(keys = keys32)))))
        assertInvalid(validated(listOf(jsonSource(storage = sqliteStorage(keys = keys32 + "key32")))))
        assertInvalid(validated(listOf(jsonSource(storage = sqliteStorage(keys = listOf(""))))))
        assertValid(validated(listOf(jsonSource(storage = sqliteStorage(keys = listOf("k".repeat(256)))))))
        assertInvalid(validated(listOf(jsonSource(storage = sqliteStorage(keys = listOf("k".repeat(257)))))))
        assertInvalid(validated(listOf(jsonSource(storage = sqliteStorage(keys = listOf("k\u0001"))))))
        // Upstream permits duplicates and untrimmed keys here (reads filter missing rows later).
        assertValid(validated(listOf(jsonSource(storage = sqliteStorage(keys = listOf("token", "token"))))))
        assertValid(validated(listOf(jsonSource(storage = sqliteStorage(keys = listOf(" tok "))))))
    }

    @Test
    fun validatesKeyringTargetsAndUsernames() {
        assertValid(validated(listOf(jsonSource(storage = keyringStorage()))))
        // Blocklist: every upstream prefix and its case variants.
        DeclarativeCredentials.BLOCKED_KEYRING_PREFIXES.forEach { prefix ->
            val target = if (prefix.endsWith(":")) "${prefix}secret" else prefix
            val message = assertInvalid(
                validated(listOf(jsonSource(storage = keyringStorage(target = target)))),
            )
            assertTrue(message.contains("blocklist"))
            val upper = assertInvalid(
                validated(listOf(jsonSource(storage = keyringStorage(target = target.uppercase())))),
            )
            assertTrue(upper.contains("blocklist"))
        }
        // Near misses are allowed.
        listOf("mytool-agent2api", "gitlab:x", "githubies", "azuretools", "myagent2api").forEach { target ->
            assertValid(validated(listOf(jsonSource(storage = keyringStorage(target = target)))))
        }
        // Empty/whitespace targets, length and control chars.
        listOf("", "   ", "t".repeat(129), "t\u0001").forEach { target ->
            assertInvalid(validated(listOf(jsonSource(storage = keyringStorage(target = target)))))
        }
        assertValid(validated(listOf(jsonSource(storage = keyringStorage(target = "t".repeat(128))))))
        // Username: null ok, empty/long/control invalid.
        assertValid(validated(listOf(jsonSource(storage = keyringStorage(username = null)))))
        assertInvalid(validated(listOf(jsonSource(storage = keyringStorage(username = "")))))
        assertInvalid(validated(listOf(jsonSource(storage = keyringStorage(username = "u".repeat(129))))))
        assertInvalid(validated(listOf(jsonSource(storage = keyringStorage(username = "u\u0001")))))
        assertValid(validated(listOf(jsonSource(storage = keyringStorage(username = "u".repeat(128))))))
    }

    @Test
    fun keyringAcceptsUsernameSemantics() {
        val anyUser = ReadStorage.Keyring("t", null)
        assertTrue(anyUser.acceptsUsername("anything"))
        val declared = ReadStorage.Keyring("t", "default")
        assertTrue(declared.acceptsUsername("default"))
        assertFalse(declared.acceptsUsername("other"))
    }

    // ---------------------------------------------------------------------------------
    // Pure helpers: selection, projection, statement
    // ---------------------------------------------------------------------------------

    @Test
    fun matchingSourcesFiltersByIdAndPlatform() {
        val declaration = Declaration(
            sources = listOf(
                jsonSource(id = "all"),
                jsonSource(id = "win", platforms = listOf("windows")),
                jsonSource(id = "mac", platforms = listOf("macos")),
                jsonSource(id = "lin", platforms = listOf("linux")),
            ),
        )
        assertEquals(
            listOf("all", "win"),
            DeclarativeCredentials.matchingSources(declaration, platform = "windows").map { it.id },
        )
        assertEquals(
            listOf("all", "mac"),
            DeclarativeCredentials.matchingSources(declaration, platform = "macos").map { it.id },
        )
        assertEquals(
            listOf("all", "lin"),
            DeclarativeCredentials.matchingSources(declaration, platform = "linux").map { it.id },
        )
        assertEquals(
            // Upstream read_declaration (declarative.rs:536-540) filters to the named source first:
            // sourceId="win" returns only "win", not the platform-wide "all".
            listOf("win"),
            DeclarativeCredentials.matchingSources(declaration, sourceId = "win", platform = "windows").map { it.id },
        )
        assertEquals(
            emptyList<Source>(),
            DeclarativeCredentials.matchingSources(declaration, sourceId = "mac", platform = "windows"),
        )
    }

    @Test
    fun projectDottedFieldsMirrorsUpstreamProjection() {
        val root = parseJsonObject(
            """
            {"auth":{"accessToken":"new","secret":"ignored"},"account":{"email":"new@x.com"}}
            """.trimIndent(),
        )
        val expected = parseJsonObject(
            """
            {"auth":{"accessToken":"new"},"account":{"email":"new@x.com"}}
            """.trimIndent(),
        )
        assertEquals(
            expected,
            DeclarativeCredentials.projectDottedFields(root, listOf("auth.accessToken", "account.email")),
        )
        // No "secret" leaks when only the leaf is declared.
        val projected = DeclarativeCredentials.projectDottedFields(root, listOf("auth.accessToken"))
        assertFalse(projected.toString().contains("secret"))
    }

    @Test
    fun projectDottedFieldsEdgeCases() {
        val root = parseJsonObject(
            """
            {"auth":{"accessToken":"new","secret":"ignored"},
             "a":1,
             "b":{"c":2},
             "list":[{"x":1}],
             "token":null}
            """.trimIndent(),
        )
        // Missing fields are skipped; an empty result means unavailable.
        assertEquals(
            parseJsonObject("{}"),
            DeclarativeCredentials.projectDottedFields(root, listOf("missing.path", "auth.missing.key")),
        )
        // JSON null values are preserved.
        assertEquals(
            parseJsonObject("""{"token":null}"""),
            DeclarativeCredentials.projectDottedFields(root, listOf("token")),
        )
        // Declaring a prefix field copies the whole subtree (including undeclared children).
        val whole = parseJsonObject("""{"auth":{"accessToken":"new","secret":"ignored"}}""")
        assertEquals(
            whole,
            DeclarativeCredentials.projectDottedFields(root, listOf("auth.accessToken", "auth")),
        )
        assertEquals(
            whole,
            DeclarativeCredentials.projectDottedFields(root, listOf("auth", "auth.accessToken")),
        )
        // A scalar at an intermediate segment blocks only that branch.
        assertEquals(
            parseJsonObject("""{"b":{"c":2}}"""),
            DeclarativeCredentials.projectDottedFields(root, listOf("a.b", "b.c")),
        )
        // Existing subtrees are converted, so deeper fields still merge in.
        val nested = parseJsonObject("""{"x":{"y":{"z":1}}}""")
        assertEquals(
            nested,
            DeclarativeCredentials.projectDottedFields(nested, listOf("x.y", "x.y.z")),
        )
        // Array traversal is not supported, but arrays copy as whole subtrees.
        assertEquals(
            parseJsonObject("""{"list":[{"x":1}]}"""),
            DeclarativeCredentials.projectDottedFields(root, listOf("list.0", "list")),
        )
        // Duplicate fields overwrite idempotently at the same key.
        assertEquals(
            parseJsonObject("""{"token":null}"""),
            DeclarativeCredentials.projectDottedFields(root, listOf("token", "token")),
        )
        assertEquals(
            parseJsonObject("{}"),
            DeclarativeCredentials.projectDottedFields(root, emptyList()),
        )
    }

    @Test
    fun sqlSelectStatementBuildsUpstreamText() {
        assertEquals(
            """SELECT "v" FROM "kv_store" WHERE "k" = ?1""",
            DeclarativeCredentials.sqlSelectStatement(sqliteStorage()),
        )
        assertEquals(
            """SELECT "value" FROM "t1" WHERE "id" = ?1""",
            DeclarativeCredentials.sqlSelectStatement(
                ReadStorage.Sqlite(location("x/y.db"), "t1", "id", "value", listOf("k")),
            ),
        )
    }

    // ---------------------------------------------------------------------------------
    // parseAndValidate composition and result accessors
    // ---------------------------------------------------------------------------------

    @Test
    fun parseAndValidateCombinesSchemaAndSemanticErrors() {
        val malformed = DeclarativeCredentials.parseAndValidate("{")
        assertTrue(!malformed.isValid)
        assertTrue(malformed.errorOrNull!!.contains("malformed"))

        val semantic = DeclarativeCredentials.parseAndValidate(
            """{"version":2,"sources":[{"id":"a","storage":${jsonFileStorageText()}}]}""",
        )
        assertTrue(!semantic.isValid)
        assertTrue(semantic.errorOrNull!!.contains("version must be 1"))

        assertValid(DeclarativeCredentials.parseAndValidate(validJson))
    }

    @Test
    fun parseResultConvenienceAccessors() {
        assertEquals(1L, DeclarativeCredentials.parse(validJson).declarationOrNull?.version)
        assertNull(DeclarativeCredentials.parse("{").declarationOrNull)
        assertNull(DeclarativeCredentials.parse(validJson).errorOrNull)
        assertTrue(DeclarativeCredentials.parse("{").errorOrNull!!.isNotEmpty())
    }
}
