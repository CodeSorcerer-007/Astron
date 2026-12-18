package com.astron.app.data

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.astron.app.core.model.TransferDirection
import com.astron.app.core.model.TransferHistoryRecord
import com.astron.app.core.model.TransportType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException

private val Context.historyDataStore by preferencesDataStore(
    name = "astron_history",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

class HistoryRepository(private val context: Context) {

    private val KEY_HISTORY_JSON = stringPreferencesKey("transfer_history_json")
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()

    val historyFlow: Flow<List<TransferHistoryRecord>> = context.historyDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { prefs ->
            decodeRecords(prefs[KEY_HISTORY_JSON]).sortedByDescending { it.timestamp }
        }

    private fun decodeRecords(rawJson: String?): List<TransferHistoryRecord> {
        if (rawJson.isNullOrBlank()) return emptyList()
        return try {
            json.decodeFromString<List<TransferHistoryRecord>>(rawJson)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    suspend fun addRecord(record: TransferHistoryRecord) = mutex.withLock {
        try {
            context.historyDataStore.edit { prefs ->
                val list = decodeRecords(prefs[KEY_HISTORY_JSON]).toMutableList()
                list.removeAll { it.id == record.id }
                list.add(0, record)
                val trimmed = list.take(100)
                prefs[KEY_HISTORY_JSON] = json.encodeToString(trimmed)
            }
        } catch (_: Throwable) {}
    }

    suspend fun recordTransfer(
        fileName: String,
        fileSize: Long,
        peerName: String,
        direction: TransferDirection,
        transportType: TransportType,
        success: Boolean,
        failureReason: String? = null
    ) {
        addRecord(
            TransferHistoryRecord(
                id = java.util.UUID.randomUUID().toString(),
                peerName = peerName,
                direction = direction,
                fileCount = 1,
                totalBytes = fileSize,
                timestamp = System.currentTimeMillis(),
                durationMs = 0L,
                status = if (success) "Completed" else "Failed",
                transportType = transportType,
                failureReason = if (success) null else failureReason
            )
        )
    }

    suspend fun deleteRecord(id: String) = mutex.withLock {
        try {
            context.historyDataStore.edit { prefs ->
                val list = decodeRecords(prefs[KEY_HISTORY_JSON]).filter { it.id != id }
                prefs[KEY_HISTORY_JSON] = json.encodeToString(list)
            }
        } catch (_: Throwable) {}
    }

    suspend fun clearHistory() = mutex.withLock {
        try {
            context.historyDataStore.edit { prefs ->
                prefs[KEY_HISTORY_JSON] = "[]"
            }
        } catch (_: Throwable) {}
    }
}
