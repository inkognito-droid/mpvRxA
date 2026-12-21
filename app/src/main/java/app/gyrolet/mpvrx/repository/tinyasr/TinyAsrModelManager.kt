/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.gyrolet.mpvrx.repository.tinyasr

import android.content.Context
import app.gyrolet.mpvrx.network.awaitResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * Downloads, verifies and unpacks the tinyasr model files into `filesDir/tinyasr/`.
 *
 * Files are fetched from the upstream repository pinned by [TinyAsrModelCatalog.ref] (with the HuggingFace mirror
 * as fallback), checked against the catalog's SHA-256 while still gzipped, then decompressed — gzip validates its
 * CRC on the way — and finally validated again by tinyasr itself when it loads.
 */
internal class TinyAsrModelManager(
  context: Context,
  private val okHttpClient: OkHttpClient,
) {
  sealed interface ModelState {
    data object Missing : ModelState

    data class Downloading(val percent: Int) : ModelState

    data object Ready : ModelState

    data object Failed : ModelState
  }

  companion object {
    private val SOURCE_BASES =
      listOf(
        "https://raw.githubusercontent.com/dkaraush/tinyasr/${TinyAsrModelCatalog.REF}/models",
        "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models",
      )
    private const val BUFFER_BYTES = 64 * 1024
  }

  private val dir = File(context.filesDir, "tinyasr")
  private val ensureMutex = Mutex()

  private val _states = MutableStateFlow(scan())
  val states: StateFlow<Map<String, ModelState>> = _states.asStateFlow()

  fun modelFile(id: String): File = File(dir, "$id.tzf")

  fun vadFile(): File = File(dir, "silero_vad.onnx")

  /**
   * Deletes the downloaded model [id] and any partial downloads of it; the shared Silero VAD stays. A session that
   * already loaded the model keeps running — the next start re-checks the files and re-downloads if still selected.
   */
  suspend fun deleteModel(id: String) {
    withContext(Dispatchers.IO) {
      ensureMutex.withLock {
        modelFile(id).delete()
        File(dir, ".$id.tzf.gz.part").delete()
        File(dir, ".$id.tzf.part").delete()
        setState(id, ModelState.Missing)
      }
    }
  }

  /**
   * Makes sure the model [id] and the shared Silero VAD file are on disk, verified and decompressed, downloading
   * whatever is missing. Progress is published through [states] as [ModelState.Downloading]; failures publish
   * [ModelState.Failed] and rethrow.
   */
  suspend fun ensureModel(id: String) {
    val model =
      TinyAsrModelCatalog.byId(id)
        ?: throw IllegalArgumentException("Unknown tinyasr model: $id")
    withContext(Dispatchers.IO) {
      ensureMutex.withLock {
        if (verify(modelFile(id), model.sizeBytes, model.sha256) && verifyVad()) {
          setState(id, ModelState.Ready)
          return@withLock
        }
        setState(id, ModelState.Downloading(0))
        try {
          val modelGz = fetch("${id}.tzf.gz", model.sizeBytes, model.sha256) { percent ->
            setState(id, ModelState.Downloading(percent))
          }
          decompress(modelGz, modelFile(id))
          if (!verifyVad()) {
            val vadGz =
              fetch(
                TinyAsrModelCatalog.VAD_FILE_NAME,
                TinyAsrModelCatalog.VAD_SIZE_BYTES,
                TinyAsrModelCatalog.VAD_SHA256,
              ) {
                setState(id, ModelState.Downloading(it))
              }
            decompress(vadGz, vadFile())
          }
          setState(id, ModelState.Ready)
        } catch (cancellation: CancellationException) {
          setState(id, ModelState.Missing)
          throw cancellation
        } catch (error: Throwable) {
          setState(id, ModelState.Failed)
          throw error
        }
      }
    }
  }

  private fun scan(): Map<String, ModelState> =
    TinyAsrModelCatalog.all.associate { model ->
      val ready = modelFile(model.id).exists() && vadFile().exists()
      model.id to if (ready) ModelState.Ready else ModelState.Missing
    }

  private fun setState(id: String, state: ModelState) {
    _states.update { it + (id to state) }
  }

  private fun verify(file: File, expectedSize: Long, expectedSha: String): Boolean {
    if (!file.exists() || file.length() != expectedSize) return false
    val digest = MessageDigest.getInstance("SHA-256")
    FileInputStream(file).use { input ->
      val buffer = ByteArray(BUFFER_BYTES)
      while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        digest.update(buffer, 0, read)
      }
    }
    return digest.digest().toHex() == expectedSha
  }

  private fun verifyVad(): Boolean =
    verify(vadFile(), TinyAsrModelCatalog.VAD_SIZE_BYTES, TinyAsrModelCatalog.VAD_SHA256)

  private suspend fun fetch(
    fileName: String,
    expectedSize: Long,
    expectedSha: String,
    onPercent: (Int) -> Unit,
  ): File {
    var lastError: Throwable? = null
    for (base in SOURCE_BASES) {
      try {
        return downloadOnce("$base/$fileName", fileName, expectedSize, expectedSha, onPercent)
      } catch (cancellation: CancellationException) {
        throw cancellation
      } catch (error: Throwable) {
        lastError = error
      }
    }
    throw IOException("Could not download $fileName", lastError)
  }

  private suspend fun downloadOnce(
    url: String,
    fileName: String,
    expectedSize: Long,
    expectedSha: String,
    onPercent: (Int) -> Unit,
  ): File {
    dir.mkdirs()
    val request = Request.Builder().url(url).build()
    okHttpClient.newCall(request).awaitResponse().use { response ->
      if (!response.isSuccessful) throw IOException("HTTP ${response.code} for $url")
      val body = response.body
      val temp = File(dir, ".$fileName.part")
      val digest = MessageDigest.getInstance("SHA-256")
      var received = 0L
      var lastPercent = -1
      try {
        body.byteStream().use { input ->
          FileOutputStream(temp).use { output ->
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
              val read = input.read(buffer)
              if (read < 0) break
              output.write(buffer, 0, read)
              digest.update(buffer, 0, read)
              received += read
              if (expectedSize > 0) {
                val percent = (received * 100 / expectedSize).toInt().coerceIn(0, 100)
                if (percent != lastPercent) {
                  lastPercent = percent
                  onPercent(percent)
                }
              }
            }
          }
        }
        if (expectedSize > 0 && received != expectedSize) {
          throw IOException("Size mismatch for $url: got $received, want $expectedSize")
        }
        val actual = digest.digest().toHex()
        if (actual != expectedSha) {
          throw IOException("SHA-256 mismatch for $url: got $actual")
        }
        return temp
      } catch (error: Throwable) {
        temp.delete()
        throw error
      }
    }
  }

  private fun decompress(gzip: File, target: File) {
    dir.mkdirs()
    val temp = File(dir, ".${target.name}.part")
    try {
      GZIPInputStream(FileInputStream(gzip)).use { input ->
        FileOutputStream(temp).use { output -> input.copyTo(output) }
      }
      if (target.exists() && !target.delete()) throw IOException("Cannot replace ${target.name}")
      if (!temp.renameTo(target)) {
        temp.copyTo(target, overwrite = true)
        temp.delete()
      }
    } finally {
      gzip.delete()
      temp.delete()
    }
  }

  private fun ByteArray.toHex(): String =
    joinToString(separator = "") { byte ->
      (byte.toInt() and 0xff).toString(16).padStart(2, '0')
    }
}
