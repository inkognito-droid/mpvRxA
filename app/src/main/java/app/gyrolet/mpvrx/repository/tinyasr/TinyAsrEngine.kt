/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.gyrolet.mpvrx.repository.tinyasr

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.Executors

/**
 * How much CPU on-device recognition may use; [id] matches the `tinyasr_power` preference. All modes run on the
 * pinned big cores — they differ in thread count and in tinyasr's `low_cpu` mode.
 */
internal enum class TinyAsrPower(val id: String) {
  MAX("max"),
  BALANCED("balanced"),
  SAVER("saver");

  companion object {
    fun fromId(id: String): TinyAsrPower = entries.firstOrNull { it.id == id } ?: MAX
  }
}

/** One final word of a live recognition session; [startSec]/[endSec] are seconds on the session's fed-audio clock. */
internal data class TinyAsrWord(
  val text: String,
  val startSec: Double,
  val endSec: Double,
  val join: Boolean,
)

/** One finished piece of a batch (file) transcription; times are seconds on the fed-audio clock. */
internal data class TinyAsrPiece(
  val text: String,
  val startSec: Double,
  val endSec: Double,
)

/**
 * Owns the tinyasr model handle and serializes every native call onto one dedicated thread: tinyasr objects are
 * not thread-safe per object, and the thread's CPU affinity is what the library's own workers inherit.
 *
 * Handles are tracked so a seek or stop that supersedes a session (a new [startSession] runs first) can never free
 * or reuse memory that an in-flight call still holds: every operation checks membership and becomes a no-op on a
 * stale handle.
 */
internal class TinyAsrEngine(
  private val modelManager: TinyAsrModelManager,
) {
  private val dispatcher: CoroutineDispatcher =
    Executors.newSingleThreadExecutor { runnable ->
      Thread(runnable, "tinyasr").apply { priority = Thread.NORM_PRIORITY + 1 }
    }.asCoroutineDispatcher()

  private val json = Json { ignoreUnknownKeys = true }

  private var modelsHandle = 0L
  private var loadedModelId: String? = null
  private var appliedPower: TinyAsrPower? = null
  private val openSessions = HashSet<Long>()
  private val openFiles = HashSet<Long>()

  val isNativeAvailable: Boolean get() = TinyAsrNative.isAvailable

  suspend fun startSession(
    modelId: String,
    langs: String?,
    anchorMs: Long,
    power: TinyAsrPower,
  ): TinyAsrSession =
    withContext(dispatcher) {
      ensureModelsClosed()
      ensureLoaded(modelId)
      applyPower(power)
      val handle = TinyAsrNative.sessionNew(modelsHandle, langs, null, beam = 0, lowCpu = power == TinyAsrPower.SAVER)
      openSessions += handle
      TinyAsrSession(engine = this@TinyAsrEngine, handle = handle, anchorMs = anchorMs)
    }

  suspend fun startFile(
    modelId: String,
    langs: String?,
    power: TinyAsrPower,
  ): TinyAsrFile =
    withContext(dispatcher) {
      ensureModelsClosed()
      ensureLoaded(modelId)
      applyPower(power)
      val handle = TinyAsrNative.fileNew(modelsHandle, langs, beam = 0)
      openFiles += handle
      TinyAsrFile(engine = this@TinyAsrEngine, handle = handle)
    }

  /**
   * Pins the engine thread to the fastest CPU cluster (workers inherit the affinity) and sizes the worker pool for
   * [power]; re-applied whenever the setting or the loaded model changes. tinyasr is comfortably faster than
   * realtime on big cores, so even [TinyAsrPower.SAVER] keeps up with playback most of the time.
   */
  private fun applyPower(power: TinyAsrPower) {
    if (appliedPower == power) return
    val bigCores = TinyAsrNative.pinCurrentThread()
    val base = if (bigCores > 0) bigCores else Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    val threads =
      when (power) {
        TinyAsrPower.MAX -> base
        TinyAsrPower.BALANCED -> maxOf(2, base / 2)
        TinyAsrPower.SAVER -> minOf(2, base)
      }
    TinyAsrNative.setThreads(modelsHandle, threads)
    appliedPower = power
  }

  internal suspend fun pushSession(
    handle: Long,
    pcm: FloatArray,
  ): List<TinyAsrWord> =
    withContext(dispatcher) {
      if (handle !in openSessions) return@withContext emptyList()
      parseCommits(TinyAsrNative.sessionPush(handle, pcm))
    }

  internal suspend fun finishSession(handle: Long): List<TinyAsrWord> =
    withContext(dispatcher) {
      if (handle !in openSessions) return@withContext emptyList()
      parseCommits(TinyAsrNative.sessionFinish(handle))
    }

  internal suspend fun releaseSession(handle: Long) {
    withContext(NonCancellable + dispatcher) {
      if (openSessions.remove(handle)) {
        TinyAsrNative.sessionFree(handle)
      }
    }
  }

  internal suspend fun pushFile(
    handle: Long,
    pcm: FloatArray,
  ) {
    withContext(dispatcher) {
      if (handle in openFiles) TinyAsrNative.filePush(handle, pcm)
    }
  }

  internal suspend fun drainFile(handle: Long): List<TinyAsrPiece> =
    withContext(dispatcher) {
      if (handle !in openFiles) return@withContext emptyList()
      buildList {
        while (true) {
          val payload = TinyAsrNative.fileNext(handle) ?: break
          addAll(parsePieces(payload))
        }
      }
    }

  internal suspend fun finishFile(handle: Long): List<TinyAsrPiece> =
    withContext(dispatcher) {
      if (handle !in openFiles) return@withContext emptyList()
      TinyAsrNative.fileFinish(handle)
      buildList {
        while (true) {
          val payload = TinyAsrNative.fileNext(handle) ?: break
          addAll(parsePieces(payload))
        }
      }
    }

  internal suspend fun releaseFile(handle: Long) {
    withContext(NonCancellable + dispatcher) {
      if (openFiles.remove(handle)) {
        TinyAsrNative.fileFree(handle)
      }
    }
  }

  /** Closes any handle a superseded coroutine has not released yet, then (re)loads models for [modelId]. */
  private suspend fun ensureModelsClosed() {
    openSessions.toList().forEach { handle ->
      openSessions.remove(handle)
      TinyAsrNative.sessionFree(handle)
    }
    openFiles.toList().forEach { handle ->
      openFiles.remove(handle)
      TinyAsrNative.fileFree(handle)
    }
  }

  private suspend fun ensureLoaded(modelId: String) {
    // Re-check the files even for the already-loaded model: the user may have deleted it from settings since.
    if (
      loadedModelId == modelId &&
        modelsHandle != 0L &&
        modelManager.modelFile(modelId).exists() &&
        modelManager.vadFile().exists()
    ) {
      return
    }
    check(TinyAsrNative.isAvailable) { "On-device speech recognition is unavailable in this build" }
    val modelFile = modelManager.modelFile(modelId)
    val vadFile = modelManager.vadFile()
    if (!modelFile.exists() || !vadFile.exists()) {
      modelManager.ensureModel(modelId)
    }
    if (modelsHandle != 0L) {
      TinyAsrNative.free(modelsHandle)
      modelsHandle = 0L
      loadedModelId = null
      appliedPower = null
    }
    modelsHandle = TinyAsrNative.load(modelFile.absolutePath, vadFile.absolutePath)
    loadedModelId = modelId
  }

  private fun parseCommits(payload: ByteArray): List<TinyAsrWord> =
    runCatching {
      json
        .parseToJsonElement(payload.decodeToString())
        .jsonArray
        .flatMap { event ->
          val obj = event.jsonObject
          if (obj["type"]?.jsonPrimitive?.contentOrNull != "commit") return@flatMap emptyList()
          obj["words"]?.jsonArray?.mapNotNull(::parseWord).orEmpty()
        }
    }.getOrDefault(emptyList())

  private fun parseWord(element: JsonElement): TinyAsrWord? {
    val obj = element.jsonObject
    val text = obj["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
    val start = obj["start"]?.jsonPrimitive?.doubleOrNull ?: return null
    val end = obj["end"]?.jsonPrimitive?.doubleOrNull ?: return null
    val join = obj["join"]?.jsonPrimitive?.contentOrNull == "true"
    return TinyAsrWord(text = text, startSec = start, endSec = end, join = join)
  }

  private fun parsePieces(payload: ByteArray): List<TinyAsrPiece> =
    runCatching {
      json
        .parseToJsonElement(payload.decodeToString())
        .jsonArray
        .mapNotNull { element ->
          val obj = element.jsonObject
          val text = obj["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
          val start = obj["start"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
          val end = obj["end"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
          TinyAsrPiece(text = text, startSec = start, endSec = end)
        }
    }.getOrDefault(emptyList())
}

/**
 * A live recognition session. [anchorMs] maps the session's fed-audio clock onto the playback timeline: a word at
 * `startSec` belongs at `anchorMs + startSec * 1000` of playback time.
 */
internal class TinyAsrSession
internal constructor(
  private val engine: TinyAsrEngine,
  val handle: Long,
  val anchorMs: Long,
) {
  suspend fun push(pcm: FloatArray): List<TinyAsrWord> = engine.pushSession(handle, pcm)

  suspend fun finish(): List<TinyAsrWord> = engine.finishSession(handle)

  /** Idempotent and safe to call after the session has been superseded by a seek. */
  suspend fun close() = engine.releaseSession(handle)
}

/** A batch transcription over a whole recording, fed in chunks through [push] and drained through [drain]. */
internal class TinyAsrFile
internal constructor(
  private val engine: TinyAsrEngine,
  val handle: Long,
) {
  suspend fun push(pcm: FloatArray) = engine.pushFile(handle, pcm)

  suspend fun drain(): List<TinyAsrPiece> = engine.drainFile(handle)

  suspend fun finishAndDrain(): List<TinyAsrPiece> = engine.finishFile(handle)

  suspend fun close() = engine.releaseFile(handle)
}
