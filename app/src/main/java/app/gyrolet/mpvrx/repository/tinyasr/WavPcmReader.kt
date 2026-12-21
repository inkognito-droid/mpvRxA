/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.gyrolet.mpvrx.repository.tinyasr

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Reads the canonical 16 kHz mono PCM16 WAV that [app.gyrolet.mpvrx.repository.ai.RealtimeAudioChunkExtractor]
 * writes and converts it to the mono float samples in [-1, 1] that tinyasr consumes. The RIFF layout is parsed
 * rather than assumed so a header-size change in the extractor cannot corrupt the stream silently.
 */
internal object WavPcmReader {
  fun read(file: File): FloatArray {
    FileInputStream(file).use { input ->
      val header = ByteArray(12)
      readFully(input, header)
      val riff = String(header, 0, 4, Charsets.US_ASCII)
      val wave = String(header, 8, 4, Charsets.US_ASCII)
      if (riff != "RIFF" || wave != "WAVE") throw IOException("Not a RIFF/WAVE file: ${file.name}")

      var sampleRate = 0
      var channels = 0
      var bitsPerSample = 0
      var data: ByteArray? = null
      val chunkHeader = ByteArray(8)
      while (true) {
        val read = input.read(chunkHeader)
        if (read < 0) break
        if (read < chunkHeader.size) throw IOException("Truncated WAV chunk header")
        val id = String(chunkHeader, 0, 4, Charsets.US_ASCII)
        val size =
          (chunkHeader[4].toInt() and 0xff) or
            ((chunkHeader[5].toInt() and 0xff) shl 8) or
            ((chunkHeader[6].toInt() and 0xff) shl 16) or
            ((chunkHeader[7].toInt() and 0xff) shl 24)
        when (id) {
          "fmt " -> {
            val fmt = ByteArray(size.coerceAtLeast(16))
            readFully(input, fmt)
            if (size > fmt.size) skipFully(input, size - fmt.size)
            val format = (fmt[0].toInt() and 0xff) or ((fmt[1].toInt() and 0xff) shl 8)
            channels = (fmt[2].toInt() and 0xff) or ((fmt[3].toInt() and 0xff) shl 8)
            sampleRate =
              (fmt[4].toInt() and 0xff) or
                ((fmt[5].toInt() and 0xff) shl 8) or
                ((fmt[6].toInt() and 0xff) shl 16) or
                ((fmt[7].toInt() and 0xff) shl 24)
            bitsPerSample = (fmt[14].toInt() and 0xff) or ((fmt[15].toInt() and 0xff) shl 8)
            if (format != 1) throw IOException("Unsupported WAV encoding $format")
          }
          "data" -> {
            if (size <= 0) throw IOException("WAV data chunk is empty")
            val bytes = ByteArray(size)
            readFully(input, bytes)
            data = bytes
          }
          else -> skipFully(input, size)
        }
        if (data != null) break
        if (size % 2 != 0) skipFully(input, 1) // RIFF chunks are word-aligned
      }

      val bytes = data ?: throw IOException("WAV file has no data chunk")
      if (sampleRate <= 0 || channels <= 0) throw IOException("WAV format chunk is incomplete")
      if (sampleRate != 16_000) throw IOException("WAV sample rate $sampleRate is not 16 kHz")
      if (bitsPerSample != 16) throw IOException("Unsupported WAV bit depth $bitsPerSample")
      val frameCount = bytes.size / (2 * channels)
      if (frameCount == 0) throw IOException("WAV data chunk holds no frames")

      val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
      val out = FloatArray(frameCount)
      for (frame in 0 until frameCount) {
        var mixed = 0f
        for (channel in 0 until channels) {
          // ByteBuffer's absolute getShort takes a byte index, not a sample index.
          mixed += buffer.getShort((frame * channels + channel) * 2) / 32768f
        }
        out[frame] = (mixed / channels).coerceIn(-1f, 1f)
      }
      return out
    }
  }

  private fun readFully(input: FileInputStream, target: ByteArray) {
    var offset = 0
    while (offset < target.size) {
      val read = input.read(target, offset, target.size - offset)
      if (read < 0) throw IOException("Truncated WAV file")
      offset += read
    }
  }

  private fun skipFully(input: FileInputStream, count: Int) {
    var remaining = count
    while (remaining > 0) {
      val skipped = input.skip(remaining.toLong())
      if (skipped <= 0) {
        if (input.read() < 0) throw IOException("Truncated WAV file")
        remaining--
      } else {
        remaining -= skipped.toInt()
      }
    }
  }
}
