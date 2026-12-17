package com.kaios.runner.data

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface AppDao {
    @Query("SELECT * FROM apps ORDER BY last_opened DESC")
    fun getAllApps(): Flow<List<InstalledApp>>

    @Query("SELECT * FROM apps WHERE id = :id")
    suspend fun getAppById(id: Long): InstalledApp?

    @Query("SELECT * FROM apps WHERE origin = :origin")
    suspend fun getAppByOrigin(origin: String): InstalledApp?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertApp(app: InstalledApp): Long

    @Update
    suspend fun updateApp(app: InstalledApp)

    @Delete
    suspend fun deleteApp(app: InstalledApp)

    @Query("DELETE FROM apps WHERE id = :id")
    suspend fun deleteAppById(id: Long)

    @Query("UPDATE apps SET last_opened = :timestamp WHERE id = :id")
    suspend fun updateLastOpened(id: Long, timestamp: Long)

    @Query("UPDATE apps SET granted_permissions = :permissions WHERE id = :id")
    suspend fun updateGrantedPermissions(id: Long, permissions: String)

    @Query("SELECT * FROM apps WHERE id = :id")
    fun getAppByIdFlow(id: Long): Flow<InstalledApp?>
}
