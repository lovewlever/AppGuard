package com.appguard.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface ManagedAppDao {

    @Query("SELECT * FROM managed_apps ORDER BY label COLLATE NOCASE ASC")
    fun flowAll(): Flow<List<ManagedApp>>

    @Query("SELECT * FROM managed_apps")
    suspend fun all(): List<ManagedApp>

    @Query("SELECT * FROM managed_apps WHERE packageName = :pkg")
    suspend fun get(pkg: String): ManagedApp?

    @Query("SELECT packageName FROM managed_apps")
    suspend fun allPackageNames(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(app: ManagedApp)

    @Update
    suspend fun update(app: ManagedApp)

    @Query("DELETE FROM managed_apps WHERE packageName = :pkg")
    suspend fun delete(pkg: String)

    @Query("UPDATE managed_apps SET enabledNow = :enabled WHERE packageName = :pkg")
    suspend fun setEnabled(pkg: String, enabled: Boolean)

    @Query("UPDATE managed_apps SET lastForegroundMs = :ts WHERE packageName = :pkg")
    suspend fun setForegroundTime(pkg: String, ts: Long)

    @Query("UPDATE managed_apps SET lastBackgroundMs = :ts WHERE packageName = :pkg")
    suspend fun setBackgroundTime(pkg: String, ts: Long)

    @Query("UPDATE managed_apps SET inRecents = :value WHERE packageName = :pkg")
    suspend fun setInRecents(pkg: String, value: Boolean)

    @Query("UPDATE managed_apps SET inRecents = 0")
    suspend fun clearAllRecents()

    @Query("UPDATE managed_apps SET timeoutMinutes = :minutes WHERE packageName = :pkg")
    suspend fun setTimeout(pkg: String, minutes: Int?)
}
