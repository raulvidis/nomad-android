package com.nomad.android.data.local

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class Migration5To6Test {

    @Test
    fun `orphaned routeId is sanitized to null instead of failing FK`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(null)
                .callback(object : SupportSQLiteOpenHelper.Callback(5) {
                    override fun onCreate(db: SupportSQLiteDatabase) {}
                    override fun onUpgrade(db: SupportSQLiteDatabase, o: Int, n: Int) {}
                })
                .build()
        )
        val db = helper.writableDatabase
        db.execSQL("CREATE TABLE track_routes (id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, startLat REAL NOT NULL, startLon REAL NOT NULL, endLat REAL, endLon REAL, pointCount INTEGER NOT NULL, totalDistanceMeters REAL NOT NULL, createdAt INTEGER NOT NULL, isActive INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE location_snapshots (id TEXT NOT NULL PRIMARY KEY, latitude REAL NOT NULL, longitude REAL NOT NULL, altitude REAL NOT NULL, accuracy REAL NOT NULL, timestamp INTEGER NOT NULL, isTracking INTEGER NOT NULL, routeId TEXT DEFAULT NULL)")
        db.execSQL("INSERT INTO track_routes VALUES ('r1','n',0,0,NULL,NULL,0,0,0,0)")
        db.execSQL("INSERT INTO location_snapshots VALUES ('good',1,1,1,1,1,1,'r1')")
        db.execSQL("INSERT INTO location_snapshots VALUES ('orphan',1,1,1,1,1,1,'missing')")
        db.execSQL("PRAGMA foreign_keys=ON")

        NomadDatabase.MIGRATION_5_6.migrate(db)

        db.query("SELECT routeId FROM location_snapshots WHERE id='good'").use {
            it.moveToFirst(); assertEquals("r1", it.getString(0))
        }
        db.query("SELECT routeId FROM location_snapshots WHERE id='orphan'").use {
            it.moveToFirst(); assertNull(it.getString(0))
        }
        db.close()
    }
}
