/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.gyrolet.mpvrx.repository.tinyasr

import java.util.Locale

/**
 * One on-device recognition model of [TinyAsrModelCatalog].
 *
 * [id] is the file stem of `models/<id>.tzf.gz` in the tinyasr repository and doubles as the language list
 * (`en-ru-uk` → en, ru, uk). [sha256] pins the gzip bytes at [TinyAsrModelCatalog.ref] so a download is
 * verified before it is decompressed and loaded.
 */
internal data class TinyAsrModel(
  val id: String,
  val sizeBytes: Long,
  val sha256: String,
) {
  val languages: List<String> = id.split('-')

  val displayName: String =
    languages
      .map { code -> LANGUAGE_NAMES[code] ?: code.uppercase() }
      .joinToString(", ")

  val sizeLabel: String = String.format(Locale.ROOT, "%.0f MB", sizeBytes / (1024.0 * 1024.0))

  companion object {
    private val LANGUAGE_NAMES =
      mapOf(
        "en" to "English",
        "ru" to "Russian",
        "uk" to "Ukrainian",
        "es" to "Spanish",
        "it" to "Italian",
        "pt" to "Portuguese",
        "fr" to "French",
        "de" to "German",
        "hi" to "Hindi",
        "mr" to "Marathi",
        "ur" to "Urdu",
        "ar" to "Arabic",
        "zh" to "Chinese",
        "ja" to "Japanese",
        "ko" to "Korean",
      )
  }
}

/**
 * The tinyasr models mpvRx offers for on-device speech-to-text, pinned to one upstream commit.
 *
 * The full upstream set is much larger; these cover the languages of the app's speech-to-text language picker
 * across several model groups. Every entry was downloaded from [ref] and hashed when the catalog was written.
 */
internal object TinyAsrModelCatalog {
  /** Upstream commit both the models and the vendored `tinyasr.h` / native build are pinned to. */
  const val REF = "27a9038d667b49350b529dfcadb45c210f98be75"

  const val DEFAULT_ID = "en-ru-uk"

  /** Silero VAD required by every tinyasr load; same file as `scripts/verify_tinyasr_vad.py` checks. */
  const val VAD_FILE_NAME = "silero_vad.onnx.gz"
  const val VAD_SIZE_BYTES = 1_936_861L
  const val VAD_SHA256 = "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13"

  val all: List<TinyAsrModel> =
    listOf(
      TinyAsrModel("en-ru-uk", 33_400_935L, "5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53"),
      TinyAsrModel("en-es-it-pt", 32_201_841L, "7f2dcfcf16abd076769291aff538afa48ae08697c1ec69b90c7b9896f28b2e20"),
      TinyAsrModel("fr-de", 32_274_593L, "bad824503ae2250abab9004e36e863746e540209e01200a2294314e185a6b226"),
      TinyAsrModel("hi-mr-ur", 31_845_599L, "5f537351717b1770462a9d5b5c073e02a8f861b7610afcf517f7b7127cff3840"),
      TinyAsrModel("ar", 31_288_207L, "5fe1ead077de58c3ad899b9ca8f25bf64797872ca8f8a380d41a8ed927e8cbb4"),
      TinyAsrModel("zh", 37_248_441L, "5c381dab6ed388ac485c957835e3fe0d67edaebf00c98163b0666dabab478eea"),
      TinyAsrModel("ja", 38_764_152L, "a45ae9ceefd835f445129186d305162ee40a2c7603b2c8bd762e4a51cbb303d7"),
      TinyAsrModel("ko", 37_771_646L, "90628502ceb88b0d06f7d47a0d01f2a2c5be7ff5df940050c8a58837396a24f0"),
    )

  private val byId: Map<String, TinyAsrModel> = all.associateBy(TinyAsrModel::id)

  fun byId(id: String): TinyAsrModel? = byId[id]

  fun default(): TinyAsrModel = requireNotNull(byId(DEFAULT_ID))

  /**
   * Restricts a requested speech-to-text language (possibly comma-separated) to the languages the model has;
   * tinyasr ignores codes the model lacks, and an empty result means "all of the model's languages".
   */
  fun resolveLangs(requested: String?, modelId: String): String? {
    val codes =
      requested
        ?.split(',')
        ?.map { it.trim().lowercase() }
        ?.filter { it.isNotEmpty() }
        ?.takeIf { it.isNotEmpty() }
        ?: return null
    val available = byId(modelId)?.languages ?: return null
    return codes
      .filter { it in available }
      .joinToString(",")
      .ifBlank { null }
  }
}
