/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.gyrolet.mpvrx.repository.tinyasr

/**
 * JNI surface of `libtinyasr_jni.so` (app/src/main/cpp/tinyasr), built against the tinyasr static library that
 * `scripts/build_tinyasr_android.sh` installs. The feature is compiled out of builds made without that script:
 * [isAvailable] stays false and callers must hide on-device speech-to-text.
 *
 * Returned JSON byte arrays are UTF-8 and copied out of tinyasr's internal buffers before the next native call.
 * `fileNext` returns null both when more audio is needed and after the file is done, exactly like the C API.
 */
internal object TinyAsrNative {
  val isAvailable: Boolean =
    runCatching { System.loadLibrary("tinyasr_jni") }.isSuccess

  external fun version(): Int

  external fun load(asrPath: String, vadPath: String): Long

  external fun free(models: Long)

  /** Pins the calling thread to the fastest CPU cluster and returns how many cores it got (0: nothing pinned). */
  external fun pinCurrentThread(): Int

  external fun setThreads(models: Long, threads: Int)

  external fun sessionNew(
    models: Long,
    langs: String?,
    startLang: String?,
    beam: Int,
    lowCpu: Boolean,
  ): Long

  external fun sessionPush(session: Long, pcm: FloatArray): ByteArray

  external fun sessionFinish(session: Long): ByteArray

  external fun sessionFree(session: Long)

  external fun fileNew(models: Long, langs: String?, beam: Int): Long

  external fun filePush(file: Long, pcm: FloatArray)

  external fun fileNext(file: Long): ByteArray?

  external fun fileFinish(file: Long)

  external fun fileFree(file: Long)
}
