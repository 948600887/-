package com.example.stockdiary.database

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import com.example.stockdiary.utils.AppLogger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 数据库维护策略：VACUUM 只在空闲页占比达到阈值时执行，PRAGMA optimize 在连接打开时执行。
 */
class DatabaseMaintenanceTest {

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `空闲页占比低于阈值不执行VACUUM_达到阈值才执行`() {
        assertFalse(DatabaseMaintenance.shouldVacuum(freelistCount = 0, pageCount = 100))
        assertFalse("19/100 = 19% < 20% 不应 VACUUM", DatabaseMaintenance.shouldVacuum(19, 100))
        assertTrue("20/100 = 20% 恰好达到阈值应 VACUUM", DatabaseMaintenance.shouldVacuum(20, 100))
        assertTrue(DatabaseMaintenance.shouldVacuum(30, 100))
        assertFalse("空库/异常计数不执行", DatabaseMaintenance.shouldVacuum(1, 0))
    }

    @Test
    fun `vacuumIfNeeded_阈值以下不执行SQL_阈值以上执行一次VACUUM`() {
        mockkObject(AppLogger)
        every { AppLogger.i(any<String>(), any<String>()) } just Runs
        every { AppLogger.w(any<String>(), any<String>()) } just Runs

        val sqlite = mockk<SupportSQLiteDatabase>(relaxed = true)
        val helper = mockk<SupportSQLiteOpenHelper>(relaxed = true)
        val database = mockk<StockDatabase>(relaxed = true)
        every { database.openHelper } returns helper
        every { helper.writableDatabase } returns sqlite

        val pageCursor = cursorWith(100L)
        val freeCursorLow = cursorWith(10L)
        every { sqlite.query("PRAGMA page_count") } returns pageCursor
        every { sqlite.query("PRAGMA freelist_count") } returns freeCursorLow

        assertFalse(DatabaseMaintenance.vacuumIfNeeded(database))
        verify(exactly = 0) { sqlite.execSQL("VACUUM") }

        val freeCursorHigh = cursorWith(35L)
        every { sqlite.query("PRAGMA freelist_count") } returns freeCursorHigh

        assertTrue(DatabaseMaintenance.vacuumIfNeeded(database))
        verify(exactly = 1) { sqlite.execSQL("VACUUM") }
    }

    @Test
    fun `optimizeOnOpen_执行PRAGMA optimize`() {
        val sqlite = mockk<SupportSQLiteDatabase>(relaxed = true)
        DatabaseMaintenance.optimizeOnOpen(sqlite)
        verify(exactly = 1) { sqlite.execSQL("PRAGMA optimize") }
    }

    private fun cursorWith(value: Long): Cursor {
        val cursor = mockk<Cursor>(relaxed = true)
        every { cursor.moveToFirst() } returns true
        every { cursor.getLong(0) } returns value
        return cursor
    }
}
