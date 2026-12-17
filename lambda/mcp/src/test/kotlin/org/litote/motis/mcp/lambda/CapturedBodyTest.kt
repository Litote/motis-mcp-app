package org.litote.motis.mcp.lambda

import io.ktor.utils.io.writeFully
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CapturedBodyTest {
    @Test
    fun `a body over the capacity of a byte channel (1 MiB) is written without a reader`() {
        val body = CapturedBody()
        runBlocking {
            body.writeFully(ByteArray(2_000_000) { 'x'.code.toByte() })
            body.flush()
            assertFalse(body.isClosedForWrite)
            body.flushAndClose()
        }
        assertTrue(body.isClosedForWrite)
        assertEquals(2_000_000, body.bytes().size)
    }

    @Test
    fun `a cancelled body gives its cause`() {
        val body = CapturedBody()
        val cause = IllegalArgumentException("failed")
        body.cancel(cause)
        assertTrue(body.isClosedForWrite)
        assertSame(cause, body.closedCause)
        assertSame(cause, assertFailsWith<IllegalArgumentException> { body.bytes() })
    }

    @Test
    fun `a body cancelled without cause fails too`() {
        val body = CapturedBody()
        body.cancel(null)
        assertFailsWith<IllegalStateException> { body.bytes() }
    }
}
