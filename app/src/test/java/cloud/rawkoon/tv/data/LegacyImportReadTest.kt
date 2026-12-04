package cloud.rawkoon.tv.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The split between an old database that can never be read and one that may be readable later. */
class LegacyImportReadTest {
    @Test
    fun `a corrupt file or another schema is done for good`() {
        assertTrue(isDamagedDatabase("file is not a database (code 26 SQLITE_NOTADB)"))
        assertTrue(isDamagedDatabase("file is encrypted or is not a database"))
        assertTrue(isDamagedDatabase("no such table: users"))
        assertTrue(isDamagedDatabase("no such column: pin"))
        assertTrue(isDamagedDatabase("File is NOT a database"))
    }

    @Test
    fun `a lock, a permission error or a missing volume is retried`() {
        assertFalse(isDamagedDatabase("database is locked (code 5 SQLITE_BUSY)"))
        assertFalse(isDamagedDatabase("unable to open database file (code 14 SQLITE_CANTOPEN)"))
        assertFalse(isDamagedDatabase("attempt to write a readonly database (code 8 SQLITE_READONLY)"))
        assertFalse(isDamagedDatabase(null))
        assertFalse(isDamagedDatabase(""))
    }
}
