package com.topjohnwu.magisk.test

import android.database.sqlite.SQLiteDatabase
import androidx.annotation.Keep
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.topjohnwu.magisk.core.data.magiskdb.PolicyDao
import com.topjohnwu.magisk.core.model.su.SuPolicy
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@Keep
@RunWith(AndroidJUnit4::class)
class PolicyEditTest {
    private val dao = PolicyDao()
    private val denied = SuPolicy(99897, SuPolicy.DENY, 0)

    // Exercise the production WHERE clause using Android's own SQLite engine
    // without relying on a live daemon or touching a user's policy database.
    @Test fun staleOrExpiredRowsAreNeverRecreated() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE policies(uid INTEGER PRIMARY KEY, policy INTEGER, " +
                "until INTEGER, logging INTEGER, notification INTEGER)")
            fun insert(row: SuPolicy) {
                db.execSQL("INSERT INTO policies VALUES (?, ?, ?, ?, ?)",
                    arrayOf<Any>(row.uid, row.policy, row.until, 1, 1))
            }
            fun edit(row: SuPolicy) = db.compileStatement(
                dao.editStatement(row, row.copy(logging = false))
            ).use { it.executeUpdateDelete() }

            insert(denied)
            insert(denied.copy(uid = 1099897))
            assertEquals(1, edit(denied))
            assertEquals(0, edit(denied))
            db.execSQL("DELETE FROM policies WHERE uid=99897")
            assertEquals(0, edit(denied))
            insert(denied.copy(until = 1))
            assertEquals(0, edit(denied.copy(until = 1)))
            assertEquals(0, edit(denied))
            db.rawQuery("SELECT uid, logging FROM policies ORDER BY uid", null).use { rows ->
                assertEquals(2, rows.count)
                check(rows.moveToFirst())
                assertEquals(99897, rows.getInt(0))
                assertEquals(1, rows.getInt(1))
                check(rows.moveToNext())
                assertEquals(1099897, rows.getInt(0))
                assertEquals(1, rows.getInt(1))
            }
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun editCannotMoveBetweenUsers() {
        dao.editStatement(denied, denied.copy(uid = 1099897))
    }

    @Test(expected = IllegalArgumentException::class)
    fun editCannotExtendExpiry() {
        dao.editStatement(denied.copy(until = 1), denied)
    }
}
