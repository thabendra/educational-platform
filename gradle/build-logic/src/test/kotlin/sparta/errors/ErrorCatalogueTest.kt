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
}
