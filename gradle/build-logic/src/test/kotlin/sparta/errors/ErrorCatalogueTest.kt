package sparta.errors

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ErrorCatalogueTest {

    private val good = """
        codes:
          EDIT_CONFLICT:
            http: 409
            grpc: ABORTED
            message: Someone else changed this just now. Reload and try again.
            retry: 'NO'
            notes: Version check failed
          RESEND_TOO_SOON:
            http: 429
            grpc: RESOURCE_EXHAUSTED
            message: You can request a new code in {retryAfterSec} seconds.
            retry: LATER
    """.trimIndent()

    @Test
    fun readsEveryCodeInOrder() {
        val entries = ErrorCatalogue.parse(good)

        assertEquals(listOf("EDIT_CONFLICT", "RESEND_TOO_SOON"), entries.map { it.code })
        assertEquals(ErrorEntry("RESEND_TOO_SOON", 429, "RESOURCE_EXHAUSTED",
            "You can request a new code in {retryAfterSec} seconds.", "LATER", null), entries[1])
    }

    @Test
    fun writesAnEnumConstantPerCode() {
        val java = ErrorCatalogue.render("com.example", ErrorCatalogue.parse(good))

        assertTrue(java.contains("package com.example;"))
        assertTrue(java.contains("""EDIT_CONFLICT(409, Status.Code.ABORTED, "Someone else changed this just now. Reload and try again.", Retry.NO),"""))
        assertTrue(java.contains("""RESEND_TOO_SOON(429, Status.Code.RESOURCE_EXHAUSTED, "You can request a new code in {retryAfterSec} seconds.", Retry.LATER);"""))
        assertTrue(java.contains("/** Version check failed */"))
    }

    @Test
    fun aMissingHttpOrGrpcFailsNamingTheCode() {
        val e = assertThrows(CatalogueException::class.java) {
            ErrorCatalogue.parse("""
                codes:
                  NO_HTTP: {grpc: NOT_FOUND, message: m, retry: 'NO'}
                  NO_GRPC: {http: 404, message: m, retry: 'NO'}
            """.trimIndent())
        }
        assertTrue(e.message!!.contains("NO_HTTP: http must be a number from 400 to 599 (is: missing)"), e.message)
        assertTrue(e.message!!.contains("NO_GRPC: grpc must be a gRPC status name"), e.message)
    }

    @Test
    fun unknownValuesFail() {
        val e = assertThrows(CatalogueException::class.java) {
            ErrorCatalogue.parse("""
                codes:
                  BAD_GRPC: {http: 404, grpc: MISSING, message: m, retry: 'NO'}
                  BAD_HTTP: {http: 200, grpc: NOT_FOUND, message: m, retry: 'NO'}
                  BAD_RETRY: {http: 404, grpc: NOT_FOUND, message: m, retry: SOMETIMES}
                  BARE_NO: {http: 404, grpc: NOT_FOUND, message: m, retry: NO}
                  NO_MESSAGE: {http: 404, grpc: NOT_FOUND, retry: 'NO'}
                  lower_case: {http: 404, grpc: NOT_FOUND, message: m, retry: 'NO'}
                  GRPC_OK: {http: 404, grpc: OK, message: m, retry: 'NO'}
            """.trimIndent())
        }
        val text = e.message!!
        listOf("BAD_GRPC: grpc", "BAD_HTTP: http", "BAD_RETRY: retry", "write 'NO' in quotes",
            "NO_MESSAGE: message is missing", "lower_case: a code is UPPER_SNAKE_CASE", "GRPC_OK: grpc")
            .forEach { assertTrue(text.contains(it), "missing '$it' in: $text") }
    }

    @Test
    fun anEmptyOrBrokenFileFails() {
        assertThrows(CatalogueException::class.java) { ErrorCatalogue.parse("codes: {}") }
        assertThrows(CatalogueException::class.java) { ErrorCatalogue.parse("rules: []") }
        assertThrows(CatalogueException::class.java) { ErrorCatalogue.parse("- a list") }
    }

    @Test
    fun messagesAndNotesAreEscaped() {
        val java = ErrorCatalogue.render("p", listOf(
            ErrorEntry("QUOTED", 400, "INVALID_ARGUMENT", "Say \"hi\" \\ bye", "NO", "ends */ with @tag \\u0041")))

        assertTrue(java.contains("""QUOTED(400, Status.Code.INVALID_ARGUMENT, "Say \"hi\" \\ bye", Retry.NO);"""), java)
        assertFalse(java.contains("ends */"))
        assertFalse(java.contains("\\u0041"))
    }

    // --- errors.ts (CON-03 AC-4) ---------------------------------------------------------------

    @Test
    fun theTypeScriptFileHasEveryCodeWithItsMessageAndRetryInOrder() {
        val ts = ErrorCatalogue.renderTypeScript(ErrorCatalogue.parse(good))

        assertTrue(ts.contains("""  EDIT_CONFLICT: { message: "Someone else changed this just now. Reload and try again.", retry: "NO" },"""), ts)
        assertTrue(ts.contains("""  RESEND_TOO_SOON: { message: "You can request a new code in {retryAfterSec} seconds.", retry: "LATER" },"""), ts)
        assertTrue(ts.indexOf("EDIT_CONFLICT:") < ts.indexOf("RESEND_TOO_SOON:"))
        assertTrue(ts.contains("export type Retry = \"NO\" | \"LATER\" | \"REFRESH\";"))
        assertTrue(ts.contains("} as const satisfies Record<string, ErrorInfo>;"))
        assertTrue(ts.contains("export type ErrorCode = keyof typeof ERRORS;"))
        assertFalse(ts.contains("notes"), "the notes are for developers, not the web app")
    }

    @Test
    fun theTypeScriptFileAndTheRealCatalogueAgree() {   // AC-4 on the real catalogue
        val entries = ErrorCatalogue.parse(realCatalogue())
        val ts = ErrorCatalogue.renderTypeScript(entries)
        val line = Regex("""^  ([A-Z][A-Z0-9_]*): \{ message: "((?:[^"\\]|\\.)*)", retry: "(NO|LATER|REFRESH)" },$""")
        val found = ts.lines().mapNotNull { line.find(it) }.map { Triple(it.groupValues[1], unescape(it.groupValues[2]), it.groupValues[3]) }

        assertEquals(entries.map { Triple(it.code, it.message, it.retry) }, found)
    }

    @Test
    fun typeScriptStringsAreEscaped() {
        val ts = ErrorCatalogue.renderTypeScript(listOf(
            ErrorEntry("QUOTED", 400, "INVALID_ARGUMENT", "Say \"hi\" \\ bye\nnext line", "NO", null)))

        val bs = "\\"
        val expected = "QUOTED: { message: \"Say ${bs}\"hi${bs}\" ${bs}${bs} bye${bs}nnext${bs}u2028line\", retry: \"NO\" },"
        assertTrue(ts.contains(expected), "expected $expected in:\n$ts")
    }

    @Test
    fun aCommittedFileIsUpToDateWhatEverItsLineEndings() {
        val ts = ErrorCatalogue.renderTypeScript(ErrorCatalogue.parse(good))

        assertEquals(null, ErrorCatalogue.staleness(ts, ts, "errors.ts"))
        assertEquals(null, ErrorCatalogue.staleness(ts, ts.replace("\n", "\r\n"), "errors.ts"))
    }

    @Test
    fun aMissingStaleOrHandEditedFileFailsSayingWhatToRun() {
        val ts = ErrorCatalogue.renderTypeScript(ErrorCatalogue.parse(good))

        val missing = ErrorCatalogue.staleness(ts, null, "errors.ts")!!
        assertTrue(missing.contains("errors.ts is missing: run ./gradlew :libs:platform-core:writeErrorsTs"), missing)

        val edited = ErrorCatalogue.staleness(ts, ts.replace("Reload and try again.", "Oops."), "errors.ts")!!
        assertTrue(edited.contains("first difference at line"), edited)
        assertTrue(edited.contains("found '  EDIT_CONFLICT: { message: \"Someone else changed this just now. Oops.\""), edited)
        assertTrue(edited.contains("run ./gradlew :libs:platform-core:writeErrorsTs"), edited)

        val shorter = ErrorCatalogue.staleness(ts, ts.lines().take(5).joinToString("\n"), "errors.ts")!!
        assertTrue(shorter.contains("not what error-catalogue.yaml makes"), shorter)
    }

    private fun realCatalogue(): String {
        var dir: java.io.File? = java.io.File("").absoluteFile
        while (dir != null && !dir.resolve("contracts/errors/error-catalogue.yaml").isFile) dir = dir.parentFile
        return dir!!.resolve("contracts/errors/error-catalogue.yaml").readText(Charsets.UTF_8)
    }

    private fun unescape(text: String): String =
        Regex("""\\(u[0-9a-fA-F]{4}|.)""").replace(text) { m ->
            val c = m.groupValues[1]
            when {
                c.startsWith("u") && c.length == 5 -> c.substring(1).toInt(16).toChar().toString()
                c == "n" -> "\n"
                c == "r" -> "\r"
                else -> c
            }
        }
}
