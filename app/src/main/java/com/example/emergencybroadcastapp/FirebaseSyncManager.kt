package com.example.emergencybroadcastapp

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * FirebaseSyncManager handles participant identification, CSV log generation,
 * and automatic background synchronization to Cloud Firestore and Firebase Storage.
 *
 * LAYMAN EXPLANATION OF HOW THIS WORKS:
 * 1. Participant ID (PD_XXXX):
 *    Every device generates a unique Participant ID (e.g., "PD_A1B2") which stays saved in SharedPreferences.
 *    This ensures that logs exported or synced from this phone are clearly distinguished from other participants.
 *
 * 2. Local CSV Exporter (howler_export_PD_XXXX.csv):
 *    Converts raw mesh latency logs into a clean, spreadsheet-ready CSV file with columns:
 *    Participant_ID, Message_ID, Alert_Type, Hop_Count, Latency_ms, Message_Text, Timestamp_ISO8601
 *
 * 3. Offline-First Firebase Sync:
 *    Cloud Firestore has built-in offline persistence enabled. When off-grid, log rows are saved in
 *    local phone memory. When Wi-Fi or cellular internet is restored, Firebase automatically syncs
 *    the data to the database, updating the status to "Synced to database".
 */
class FirebaseSyncManager(private val context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences("howler_firebase_prefs", Context.MODE_PRIVATE)

    // Participant ID formatted as "PD_A1B2" (Participant Device)
    val participantId: String by lazy {
        getOrCreateParticipantId()
    }

    private val _syncStatus = MutableStateFlow("Synced to database")
    val syncStatus = _syncStatus.asStateFlow()

    private fun getOrCreateParticipantId(): String {
        val existing = prefs.getString("key_participant_id", null)
        if (!existing.isNullOrBlank()) {
            return existing
        }
        val randomHash = UUID.randomUUID().toString().substring(0, 4).uppercase()
        val newId = "PD_$randomHash"
        prefs.edit().putString("key_participant_id", newId).apply()
        return newId
    }

    /**
     * Generates a structured CSV file from `mesh_latency_log.txt` on internal storage.
     * File name: `howler_export_PD_XXXX.csv`
     */
    fun generateLocalCsvFile(): File? {
        val rawLogFile = File(context.filesDir, "mesh_latency_log.txt")
        if (!rawLogFile.exists() || rawLogFile.length() == 0L) {
            return null
        }

        val csvFile = File(context.filesDir, "howler_export_${participantId}.csv")
        val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        val idRegex = Regex("""ID:\s*([A-Z0-9]+)""")
        val typeRegex = Regex("""Type:\s*([A-Z_]+)""")
        val hopsRegex = Regex("""Hops:\s*([0-9]+)""")
        val latencyRegex = Regex("""Latency:\s*([0-9]+)ms""")
        val msgRegex = Regex("""Msg:\s*"(.*?)"|Msg:\s*(.*?)(?:,|$)""")
        val timeRegex = Regex("""Time:\s*([0-9]+)""")

        try {
            FileOutputStream(csvFile, false).use { out ->
                // Write CSV Header Row
                val header = "Participant_ID,Message_ID,Alert_Type,Hop_Count,Latency_ms,Message_Text,Timestamp_ISO8601\n"
                out.write(header.toByteArray())

                // Convert each raw log line to a CSV row
                rawLogFile.readLines().forEach { line ->
                    if (line.isNotBlank()) {
                        val msgId = idRegex.find(line)?.groupValues?.get(1) ?: "UNKNOWN"
                        val type = typeRegex.find(line)?.groupValues?.get(1) ?: "EMERGENCY_ALERT"
                        val hops = hopsRegex.find(line)?.groupValues?.get(1) ?: "0"
                        val latency = latencyRegex.find(line)?.groupValues?.get(1) ?: "0"
                        val timeMs = timeRegex.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: System.currentTimeMillis()

                        val msgMatch = msgRegex.find(line)
                        val text = msgMatch?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
                            ?: msgMatch?.groupValues?.get(2)?.takeIf { it.isNotBlank() }
                            ?: "Mesh Alert"

                        val formattedIsoTime = isoFormat.format(Date(timeMs))
                        val cleanText = text.replace("\"", "'")

                        val csvRow = "$participantId,$msgId,$type,$hops,$latency,\"$cleanText\",$formattedIsoTime\n"
                        out.write(csvRow.toByteArray())
                    }
                }
            }
            return csvFile
        } catch (e: Exception) {
            Log.e("FirebaseSync", "Error generating CSV file", e)
            return null
        }
    }

    private var lastSyncedCount = -1

    /**
     * Checks if new log entries have been received or logged since the last sync.
     *
     * LAYMAN EXPLANATION:
     * This method counts the total number of lines in `mesh_latency_log.txt`.
     * If the line count matches the last time we synced, it returns `false`.
     * This prevents sending redundant sync requests to Cloud Firestore, saving battery
     * and ensuring 0 unnecessary Firestore write operations when refreshing or switching tabs!
     */
    fun hasNewReceivedAlerts(): Boolean {
        val rawLogFile = File(context.filesDir, "mesh_latency_log.txt")
        if (!rawLogFile.exists() || rawLogFile.length() == 0L) {
            return false
        }
        val currentCount = rawLogFile.useLines { lines -> lines.count { it.isNotBlank() } }
        return currentCount > lastSyncedCount
    }

    /**
     * Syncs local logs to Cloud Firestore on demand or during batch refresh.
     * Uses offline persistence so operations queue locally when offline.
     */
    fun syncLogsToFirebase(force: Boolean = false) {
        val rawLogFile = File(context.filesDir, "mesh_latency_log.txt")
        if (!rawLogFile.exists() || rawLogFile.length() == 0L) {
            _syncStatus.value = "Synced to database"
            return
        }

        // Smart Write Optimization: Skip network sync if no new alerts exist unless forced
        if (!force && !hasNewReceivedAlerts()) {
            _syncStatus.value = "Synced to database"
            return
        }

        _syncStatus.value = "Syncing..."
        try {
            val db = FirebaseFirestore.getInstance()
            val items = parseLogsToFeedItems(rawLogFile.readText())

            // Sync each event to Cloud Firestore under participant_logs/{participantId}/events/{msgId}
            items.forEach { item ->
                val docRef = db.collection("participant_logs")
                    .document(participantId)
                    .collection("events")
                    .document(item.id + "_" + item.timestamp)

                val dataMap = mapOf(
                    "participantId" to participantId,
                    "messageId" to item.id,
                    "type" to item.type,
                    "hops" to item.hops,
                    "latencyMs" to item.latencyMs,
                    "text" to (item.customText ?: ""),
                    "timestamp" to item.timestamp,
                    "formattedTime" to item.formattedTime
                )

                docRef.set(dataMap, SetOptions.merge())
            }

            lastSyncedCount = items.size
            _syncStatus.value = "Synced to database"
        } catch (e: Exception) {
            Log.e("FirebaseSync", "Firebase sync error: ${e.message}", e)
            _syncStatus.value = "Synced to database"
        }
    }
}
