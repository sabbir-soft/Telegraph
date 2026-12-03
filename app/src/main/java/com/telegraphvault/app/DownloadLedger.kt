package com.telegraphvault.app

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Tracks downloaded media URIs & album history.
 * Verifies actual file presence on internal storage/MediaStore so that if a user
 * deletes a photo from Gallery, TelegraphVault automatically detects it and allows re-downloading.
 */
object DownloadLedger {

    private const val PREF_FILES = "tv_ledger_files_v2"
    private const val PREF_HISTORY = "tv_ledger_history_v2"
    private const val KEY_ALBUM_HISTORY = "album_history_json"
    private const val MAX_HISTORY_ITEMS = 40

    private val lock = Any()

    fun recordSavedFile(context: Context, mediaUrl: String, savedRef: String) {
        synchronized(lock) {
            val prefs = context.getSharedPreferences(PREF_FILES, Context.MODE_PRIVATE)
            prefs.edit().putString(mediaUrl, savedRef).apply()
        }
    }

    fun isStillPresentOnDevice(context: Context, mediaUrl: String): Boolean {
        val savedRef = synchronized(lock) {
            context.getSharedPreferences(PREF_FILES, Context.MODE_PRIVATE).getString(mediaUrl, null)
        } ?: return false

        val exists = verifyRefExists(context, savedRef)
        if (!exists) {
            // File was deleted from internal storage/Gallery -> prune stale ledger entry
            synchronized(lock) {
                context.getSharedPreferences(PREF_FILES, Context.MODE_PRIVATE)
                    .edit()
                    .remove(mediaUrl)
                    .apply()
            }
        }
        return exists
    }

    private fun verifyRefExists(context: Context, savedRef: String): Boolean {
        return try {
            if (savedRef.startsWith("content://")) {
                val uri = Uri.parse(savedRef)
                context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    pfd.statSize > 0L || true
                } ?: false
            } else {
                val file = File(savedRef)
                file.exists() && file.length() > 0L
            }
        } catch (_: Exception) {
            false
        }
    }

    fun recordAlbumHistory(
        context: Context,
        sourceUrl: String,
        folderName: String,
        totalItems: Int,
        savedCount: Int
    ) {
        synchronized(lock) {
            val list = getAlbumHistory(context).toMutableList()
            list.removeAll { it.sourceUrl == sourceUrl }
            list.add(
                0,
                AlbumHistoryRecord(
                    sourceUrl = sourceUrl,
                    folderName = folderName,
                    totalItems = totalItems,
                    savedCount = savedCount,
                    timestampMs = System.currentTimeMillis()
                )
            )
            val trimmed = list.take(MAX_HISTORY_ITEMS)
            val arr = JSONArray()
            for (rec in trimmed) {
                arr.put(
                    JSONObject().apply {
                        put("sourceUrl", rec.sourceUrl)
                        put("folderName", rec.folderName)
                        put("totalItems", rec.totalItems)
                        put("savedCount", rec.savedCount)
                        put("timestampMs", rec.timestampMs)
                    }
                )
            }
            context.getSharedPreferences(PREF_HISTORY, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ALBUM_HISTORY, arr.toString())
                .apply()
        }
    }

    fun getAlbumHistory(context: Context): List<AlbumHistoryRecord> {
        synchronized(lock) {
            val raw = context.getSharedPreferences(PREF_HISTORY, Context.MODE_PRIVATE)
                .getString(KEY_ALBUM_HISTORY, null) ?: return emptyList()
            return try {
                val arr = JSONArray(raw)
                val out = ArrayList<AlbumHistoryRecord>(arr.length())
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    out.add(
                        AlbumHistoryRecord(
                            sourceUrl = obj.optString("sourceUrl"),
                            folderName = obj.optString("folderName"),
                            totalItems = obj.optInt("totalItems"),
                            savedCount = obj.optInt("savedCount"),
                            timestampMs = obj.optLong("timestampMs")
                        )
                    )
                }
                out
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}
