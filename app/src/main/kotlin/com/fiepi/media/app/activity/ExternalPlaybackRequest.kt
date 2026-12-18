/*
 * IsekaiPlayer - Sovereign above myriad realms; shatter every mortal cipher.
 * Copyright (C) 2026 onlymash
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.fiepi.media.app.activity

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import com.fiepi.media.domain.player.model.ExternalSubtitle
import com.fiepi.media.domain.utils.FileUtils
import com.fiepi.media.domain.utils.SubtitleUtils

const val ACTION_MX_RESULT_VIEW = "com.mxtech.intent.result.VIEW"

data class ExternalPlaybackRequest(
    val uri: Uri,
    val title: String,
    val startPositionMs: Long?,
    val returnResult: Boolean,
    val headers: Map<String, String>,
    val subtitles: List<ExternalSubtitle>
)

internal data class RawExternalPlaybackExtras(
    val title: String? = null,
    val forceName: String? = null,
    val fileName: String? = null,
    val positionRaw: Any? = null,
    val startFromRaw: Any? = null,
    val fromStart: Boolean = false,
    val returnResult: Boolean = false,
    val bundleHeaders: Map<String, String>? = null,
    val arrayHeaders: Array<String>? = null,
    val subUrls: List<String> = emptyList(),
    val subNames: List<String> = emptyList(),
    val subFilenames: List<String> = emptyList(),
    val fallbackSubtitleLocation: String? = null
)

internal data class ParsedExternalPlaybackPayload(
    val title: String,
    val startPositionMs: Long?,
    val returnResult: Boolean,
    val headers: Map<String, String>,
    val subtitles: List<ExternalSubtitle>
)

internal data class ExternalPlaybackResultFields(
    val action: String,
    val positionInt: Int,
    val extraPositionMs: Long,
    val durationInt: Int?,
    val endBy: String
)

fun parseExternalPlaybackRequest(
    intent: Intent,
    fallbackTitleProvider: (Uri) -> String
): ExternalPlaybackRequest? {
    val data = intent.data ?: return null
    val extras = intent.extras

    @Suppress("DEPRECATION")
    val positionRaw = extras?.get("position")
    @Suppress("DEPRECATION")
    val startFromRaw = extras?.get("startfrom")

    val bundleHeaders = extractBundleHeaders(intent.getBundleExtra("headers"))
    val arrayHeaders = intent.getStringArrayExtra("headers")

    val subUrls = extractUriOrStringList(intent, "subs")
    val subNames = extractStringList(intent, "subs.name")
    val subFilenames = extractStringList(intent, "subs.filename")
    val fallbackSubtitleLocation = intent.getStringExtra("subtitles_location")

    val rawExtras = RawExternalPlaybackExtras(
        title = intent.getStringExtra("title"),
        forceName = intent.getStringExtra("forcename"),
        fileName = intent.getStringExtra("filename"),
        positionRaw = positionRaw,
        startFromRaw = startFromRaw,
        fromStart = intent.getBooleanExtra("from_start", false),
        returnResult = intent.getBooleanExtra("return_result", false),
        bundleHeaders = bundleHeaders,
        arrayHeaders = arrayHeaders,
        subUrls = subUrls,
        subNames = subNames,
        subFilenames = subFilenames,
        fallbackSubtitleLocation = fallbackSubtitleLocation
    )

    val parsed = parseExternalPlaybackPayload(
        extras = rawExtras,
        fallbackTitleProvider = { fallbackTitleProvider(data) }
    )

    return ExternalPlaybackRequest(
        uri = data,
        title = parsed.title,
        startPositionMs = parsed.startPositionMs,
        returnResult = parsed.returnResult,
        headers = parsed.headers,
        subtitles = parsed.subtitles
    )
}

internal fun parseExternalPlaybackPayload(
    extras: RawExternalPlaybackExtras,
    fallbackTitleProvider: () -> String
): ParsedExternalPlaybackPayload {
    val title = extras.title?.trim()?.takeIf { it.isNotEmpty() }
        ?: extras.forceName?.trim()?.takeIf { it.isNotEmpty() }
        ?: extras.fileName?.trim()?.takeIf { it.isNotEmpty() }?.let {
            FileUtils.extractNameWithoutExtension(it).ifBlank { it }
        }
        ?: fallbackTitleProvider().ifBlank { "External Media" }

    val startPositionMs = parseExternalPositionMs(
        positionRaw = extras.positionRaw,
        startFromRaw = extras.startFromRaw,
        fromStart = extras.fromStart
    )

    val headers = parseExternalHeaders(
        bundleHeaders = extras.bundleHeaders,
        arrayHeaders = extras.arrayHeaders
    )

    val subtitles = parseExternalSubtitles(
        subUrls = extras.subUrls,
        subNames = extras.subNames,
        subFilenames = extras.subFilenames,
        fallbackSubtitleLocation = extras.fallbackSubtitleLocation
    )

    return ParsedExternalPlaybackPayload(
        title = title,
        startPositionMs = startPositionMs,
        returnResult = extras.returnResult,
        headers = headers,
        subtitles = subtitles
    )
}

internal fun parseExternalPositionMs(
    positionRaw: Any?,
    startFromRaw: Any?,
    fromStart: Boolean
): Long? {
    val explicitPos = anyToNonNegativeLong(positionRaw) ?: anyToNonNegativeLong(startFromRaw)
    if (explicitPos != null) return explicitPos
    return if (fromStart) 0L else null
}

internal fun parseExternalHeaders(
    bundleHeaders: Map<String, String>?,
    arrayHeaders: Array<String>?
): Map<String, String> {
    val result = LinkedHashMap<String, String>()
    bundleHeaders?.forEach { (key, value) ->
        val k = key.trim()
        val v = value.trim()
        if (k.isNotEmpty() && v.isNotEmpty()) {
            result[k] = v
        }
    }
    if (arrayHeaders != null) {
        var i = 0
        while (i + 1 < arrayHeaders.size) {
            val k = arrayHeaders[i].trim()
            val v = arrayHeaders[i + 1].trim()
            if (k.isNotEmpty() && v.isNotEmpty()) {
                result[k] = v
            }
            i += 2
        }
    }
    return result
}

internal fun parseExternalSubtitles(
    subUrls: List<String>,
    subNames: List<String>,
    subFilenames: List<String>,
    fallbackSubtitleLocation: String?
): List<ExternalSubtitle> {
    val seenUrls = HashSet<String>()
    val result = ArrayList<ExternalSubtitle>()

    subUrls.forEachIndexed { index, rawUrl ->
        val url = rawUrl.trim()
        if (url.isEmpty() || !seenUrls.add(url)) return@forEachIndexed

        val rawTitle = subNames.getOrNull(index)?.trim()?.takeIf { it.isNotEmpty() }
        val rawLangOrFile = subFilenames.getOrNull(index)?.trim()?.takeIf { it.isNotEmpty() }

        val ext = ExternalSubtitle.extractExtension(url)
            ?: rawLangOrFile?.takeIf { it.contains('.') }?.let { ExternalSubtitle.extractExtension(it) }
            ?: rawTitle?.let { ExternalSubtitle.extractExtension(it) }

        // Moonfin passes language codes (e.g. "chi", "eng") in subs.filename rather than filenames.
        val lang = if (rawLangOrFile != null && !rawLangOrFile.contains('.')) {
            rawLangOrFile
        } else {
            SubtitleUtils.extractLanguageCode(rawLangOrFile ?: url)
        }

        result.add(
            ExternalSubtitle(
                url = url,
                language = lang,
                extension = ext,
                mimeType = ExternalSubtitle.resolveMimeType(ext),
                title = rawTitle
            )
        )
    }

    if (result.isEmpty()) {
        val fallbackUrl = fallbackSubtitleLocation?.trim().orEmpty()
        if (fallbackUrl.isNotEmpty() && seenUrls.add(fallbackUrl)) {
            val ext = ExternalSubtitle.extractExtension(fallbackUrl)
            result.add(
                ExternalSubtitle(
                    url = fallbackUrl,
                    language = SubtitleUtils.extractLanguageCode(fallbackUrl),
                    extension = ext,
                    mimeType = ExternalSubtitle.resolveMimeType(ext)
                )
            )
        }
    }

    return result
}

internal fun buildExternalResultFields(
    positionMs: Long,
    durationMs: Long,
    completed: Boolean
): ExternalPlaybackResultFields {
    val clampedPos = positionMs.coerceAtLeast(0L)
    val clampedDuration = durationMs.takeIf { it > 0L }
        ?.coerceAtMost(Int.MAX_VALUE.toLong())
        ?.toInt()
    return ExternalPlaybackResultFields(
        action = ACTION_MX_RESULT_VIEW,
        positionInt = clampedPos.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        extraPositionMs = clampedPos,
        durationInt = clampedDuration,
        endBy = if (completed) "playback_completion" else "user"
    )
}

fun buildExternalPlaybackResultIntent(
    positionMs: Long,
    durationMs: Long,
    completed: Boolean
): Intent {
    val fields = buildExternalResultFields(
        positionMs = positionMs,
        durationMs = durationMs,
        completed = completed
    )
    return Intent(fields.action).apply {
        putExtra("position", fields.positionInt)
        putExtra("extra_position", fields.extraPositionMs)
        fields.durationInt?.let { putExtra("duration", it) }
        putExtra("end_by", fields.endBy)
    }
}

private fun anyToNonNegativeLong(value: Any?): Long? {
    val parsed = when (value) {
        is Int -> value.toLong()
        is Long -> value
        is Short -> value.toLong()
        is Byte -> value.toLong()
        is Float -> value.toLong()
        is Double -> value.toLong()
        is String -> value.trim().toLongOrNull()
        else -> null
    }
    return parsed?.takeIf { it >= 0L }
}

private fun extractBundleHeaders(bundle: Bundle?): Map<String, String>? {
    if (bundle == null || bundle.isEmpty) return null
    val map = LinkedHashMap<String, String>()
    for (key in bundle.keySet()) {
        val value = bundle.getString(key) ?: continue
        if (key.isNotBlank() && value.isNotBlank()) {
            map[key] = value
        }
    }
    return map.takeIf { it.isNotEmpty() }
}

private fun extractUriOrStringList(intent: Intent, key: String): List<String> {
    val extras = intent.extras ?: return emptyList()

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        intent.getParcelableArrayExtra(key, Uri::class.java)?.let { arr ->
            return arr.mapNotNull { it.toString().takeIf(String::isNotBlank) }
        }
        intent.getParcelableArrayListExtra(key, Uri::class.java)?.let { list ->
            return list.mapNotNull { it.toString().takeIf(String::isNotBlank) }
        }
    } else {
        @Suppress("DEPRECATION")
        val raw = extras.get(key)
        when (raw) {
            is Array<*> -> {
                return raw.mapNotNull { item ->
                    when (item) {
                        is Uri -> item.toString()
                        is String -> item
                        else -> null
                    }?.takeIf(String::isNotBlank)
                }
            }

            is List<*> -> {
                return raw.mapNotNull { item ->
                    when (item) {
                        is Uri -> item.toString()
                        is String -> item
                        else -> null
                    }?.takeIf(String::isNotBlank)
                }
            }
        }
    }

    intent.getStringArrayExtra(key)?.let { arr ->
        return arr.mapNotNull { it.takeIf(String::isNotBlank) }
    }
    intent.getStringArrayListExtra(key)?.let { list ->
        return list.mapNotNull { it.takeIf(String::isNotBlank) }
    }
    intent.getStringExtra(key)?.takeIf(String::isNotBlank)?.let { single ->
        return listOf(single)
    }
    return emptyList()
}

private fun extractStringList(intent: Intent, key: String): List<String> {
    intent.getStringArrayExtra(key)?.let { return it.toList() }
    intent.getStringArrayListExtra(key)?.let { return it.toList() }
    val extras = intent.extras ?: return emptyList()
    @Suppress("DEPRECATION")
    val raw = extras.get(key)
    return when (raw) {
        is Array<*> -> raw.map { (it as? CharSequence)?.toString().orEmpty() }
        is List<*> -> raw.map { (it as? CharSequence)?.toString().orEmpty() }
        is CharSequence -> listOf(raw.toString())
        else -> emptyList()
    }
}
