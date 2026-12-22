package ir.solina.files.core.download

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ResumePolicyTest {
    private val tag = "\"v1\""

    @Test fun acceptsExactRemainder() {
        assertEquals(12L, ResumePolicy.total(5, 7, "bytes 5-11/12", tag, tag))
    }

    @Test fun rejectsWrongOffsetsLengthsAndValidators() {
        for (range in listOf(null, "bytes 4-11/12", "bytes 5-10/12", "bytes */5", "bytes 5-11/13")) {
            assertTrue(runCatching { ResumePolicy.total(5, 7, range, tag, tag) }.exceptionOrNull() is IOException)
        }
        assertTrue(runCatching { ResumePolicy.total(5, 7, "bytes 5-11/12", tag, "\"v2\"") }.isFailure)
        assertTrue(runCatching { ResumePolicy.total(5, 6, "bytes 5-11/12", tag, tag) }.isFailure)
        assertNull(ResumePolicy.validator("W/$tag"))
    }

    @Test fun malformedEntityTagsAreNotStrongValidators() {
        for (invalid in listOf("foo", "W/\"v1\"", "\"v 1\"", "\"v\"1\"", "\"v\n1\"")) {
            assertNull(invalid, ResumePolicy.validator(invalid))
        }
        assertEquals("\"\"", ResumePolicy.validator("\"\""))
    }
}
