package com.example.downloader.streaming

import android.util.Xml
import com.example.downloader.model.MediaTrack
import com.example.downloader.model.SubtitleTrack
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.net.URI

data class DashRepresentation(
    val track: MediaTrack,
    val initUrl: String?,
    val segmentUrls: List<String>
)

data class DashManifest(
    val url: String,
    val durationSec: Double = 0.0,
    val isLive: Boolean = false,
    val isDrmProtected: Boolean = false,
    val drmReason: String? = null,
    val videoRepresentations: List<DashRepresentation> = emptyList(),
    val audioRepresentations: List<DashRepresentation> = emptyList(),
    val subtitleTracks: List<SubtitleTrack> = emptyList()
)

/**
 * MPEG-DASH (.mpd) XML manifest parser using Android's XmlPullParser.
 * Identifies video/audio/subtitle AdaptationSets, Representations, SegmentTemplate/SegmentList/BaseURL,
 * and flags ContentProtection (DRM) schemes strictly without attempting any bypass.
 */
object DashParser {

    fun parse(xml: String, baseUrl: String): DashManifest {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(StringReader(xml))

        var isLive = false
        var durationSec = 0.0
        var mpdBaseUrl: String? = null
        var drmReason: String? = null

        val videoReps = mutableListOf<DashRepresentation>()
        val audioReps = mutableListOf<DashRepresentation>()
        val subtitleTracks = mutableListOf<SubtitleTrack>()

        // Current AdaptationSet state
        var inAdaptationSet = false
        var adaptMime = ""
        var adaptContentType = ""
        var adaptLang: String? = null
        var adaptBaseUrl: String? = null
        var adaptDrm = false
        var adaptSegTemplate: SegTemplate? = null

        // Current Representation state
        var inRepresentation = false
        var repId = ""
        var repMime = ""
        var repCodecs: String? = null
        var repWidth = 0
        var repHeight = 0
        var repBandwidth = 0L
        var repBaseUrl: String? = null
        var repDrm = false
        var repSegTemplate: SegTemplate? = null
        val repSegmentListUrls = mutableListOf<String>()
        var repListInitUrl: String? = null

        // SegmentTimeline tracking
        var currentTimelineTarget: SegTemplate? = null
        var timelineStartTime = 0L

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val tag = parser.name.substringAfter(':')
                    when (tag) {
                        "MPD" -> {
                            isLive = parser.getAttributeValue(null, "type").equals("dynamic", ignoreCase = true)
                            durationSec = parseIsoDuration(parser.getAttributeValue(null, "mediaPresentationDuration"))
                        }
                        "BaseURL" -> {
                            val text = readText(parser).trim()
                            if (text.isNotEmpty()) {
                                when {
                                    inRepresentation -> repBaseUrl = text
                                    inAdaptationSet -> adaptBaseUrl = text
                                    else -> mpdBaseUrl = text
                                }
                            }
                        }
                        "ContentProtection" -> {
                            val scheme = parser.getAttributeValue(null, "schemeIdUri")?.lowercase().orEmpty()
                            if (scheme.isNotEmpty() && !scheme.contains("mp4protection:2011")) {
                                val label = when {
                                    scheme.contains("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed") -> "Widevine DRM"
                                    scheme.contains("9a04f079-9840-4286-ab92-e65be0885f95") -> "PlayReady DRM"
                                    scheme.contains("94ce86fb-07ff-4f43-adb8-93d2fa968ca2") -> "FairPlay DRM"
                                    else -> "DRM ContentProtection"
                                }
                                if (inRepresentation) repDrm = true
                                else if (inAdaptationSet) adaptDrm = true
                                if (drmReason == null) drmReason = label
                            }
                        }
                        "AdaptationSet" -> {
                            inAdaptationSet = true
                            adaptMime = parser.getAttributeValue(null, "mimeType").orEmpty()
                            adaptContentType = parser.getAttributeValue(null, "contentType").orEmpty()
                            adaptLang = parser.getAttributeValue(null, "lang")
                            adaptBaseUrl = null
                            adaptDrm = false
                            adaptSegTemplate = null
                        }
                        "Representation" -> {
                            inRepresentation = true
                            repId = parser.getAttributeValue(null, "id").orEmpty()
                            repMime = parser.getAttributeValue(null, "mimeType").orEmpty().ifBlank { adaptMime }
                            repCodecs = parser.getAttributeValue(null, "codecs")
                            repWidth = parser.getAttributeValue(null, "width")?.toIntOrNull() ?: 0
                            repHeight = parser.getAttributeValue(null, "height")?.toIntOrNull() ?: 0
                            repBandwidth = parser.getAttributeValue(null, "bandwidth")?.toLongOrNull() ?: 0L
                            repBaseUrl = null
                            repDrm = adaptDrm
                            repSegTemplate = null
                            repSegmentListUrls.clear()
                            repListInitUrl = null
                        }
                        "SegmentTemplate" -> {
                            val t = SegTemplate(
                                media = parser.getAttributeValue(null, "media"),
                                initialization = parser.getAttributeValue(null, "initialization"),
                                timescale = parser.getAttributeValue(null, "timescale")?.toLongOrNull() ?: 1L,
                                duration = parser.getAttributeValue(null, "duration")?.toLongOrNull() ?: 0L,
                                startNumber = parser.getAttributeValue(null, "startNumber")?.toIntOrNull() ?: 1
                            )
                            if (inRepresentation) repSegTemplate = t else adaptSegTemplate = t
                            currentTimelineTarget = t
                            timelineStartTime = 0L
                        }
                        "S" -> {
                            val target = currentTimelineTarget
                            if (target != null) {
                                val explicitT = parser.getAttributeValue(null, "t")?.toLongOrNull()
                                if (explicitT != null) timelineStartTime = explicitT
                                val d = parser.getAttributeValue(null, "d")?.toLongOrNull() ?: 0L
                                val r = parser.getAttributeValue(null, "r")?.toIntOrNull() ?: 0
                                if (d > 0L) {
                                    val repeats = (r.coerceAtLeast(0)) + 1
                                    for (k in 0 until repeats.coerceAtMost(5000)) {
                                        target.timelineTimes.add(timelineStartTime)
                                        timelineStartTime += d
                                    }
                                }
                            }
                        }
                        "Initialization" -> {
                            val src = parser.getAttributeValue(null, "sourceURL")
                            if (inRepresentation && !src.isNullOrBlank()) {
                                repListInitUrl = src
                            }
                        }
                        "SegmentURL" -> {
                            val media = parser.getAttributeValue(null, "media")
                            if (inRepresentation && !media.isNullOrBlank()) {
                                repSegmentListUrls.add(media)
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    val tag = parser.name.substringAfter(':')
                    when (tag) {
                        "SegmentTemplate" -> currentTimelineTarget = null
                        "Representation" -> {
                            val effectiveBase = resolveChain(baseUrl, mpdBaseUrl, adaptBaseUrl, repBaseUrl)
                            val template = repSegTemplate ?: adaptSegTemplate
                            val (initUrl, segUrls) = buildSegmentUrls(
                                effectiveBase = effectiveBase,
                                repId = repId,
                                repBandwidth = repBandwidth,
                                durationSec = durationSec,
                                template = template,
                                listInit = repListInitUrl,
                                listSegments = repSegmentListUrls
                            )

                            val isAudio = adaptContentType.equals("audio", true) ||
                                repMime.startsWith("audio/", true)
                            val isSubtitle = adaptContentType.equals("text", true) ||
                                repMime.contains("vtt", true) ||
                                repMime.contains("ttml", true)

                            if (isSubtitle && (segUrls.isNotEmpty() || effectiveBase.isNotBlank())) {
                                subtitleTracks.add(
                                    SubtitleTrack(
                                        label = adaptLang ?: repId.ifBlank { "Subtitle" },
                                        language = adaptLang,
                                        url = segUrls.firstOrNull() ?: effectiveBase,
                                        mimeType = repMime
                                    )
                                )
                            } else {
                                val label = buildString {
                                    if (isAudio) {
                                        append(adaptLang?.uppercase() ?: "Audio")
                                    } else if (repHeight > 0) {
                                        append("${repHeight}p")
                                    } else {
                                        append(repId.ifBlank { "Video" })
                                    }
                                    if (repBandwidth > 0L) {
                                        val mbps = repBandwidth / 1_000_000.0
                                        append(if (mbps >= 1.0) " • %.1f Mbps".format(mbps) else " • ${repBandwidth / 1000} kbps")
                                    }
                                }
                                val track = MediaTrack(
                                    id = repId.ifBlank { label },
                                    label = label,
                                    url = baseUrl,
                                    mimeType = repMime.ifBlank { null },
                                    codecs = repCodecs,
                                    width = repWidth,
                                    height = repHeight,
                                    bandwidthBps = repBandwidth,
                                    language = adaptLang,
                                    isAudioOnly = isAudio,
                                    isDrmProtected = repDrm
                                )
                                val rep = DashRepresentation(track, initUrl, segUrls)
                                if (isAudio) audioReps.add(rep) else videoReps.add(rep)
                            }
                            inRepresentation = false
                        }
                        "AdaptationSet" -> {
                            inAdaptationSet = false
                        }
                    }
                }
            }
            event = parser.next()
        }

        return DashManifest(
            url = baseUrl,
            durationSec = durationSec,
            isLive = isLive,
            isDrmProtected = drmReason != null,
            drmReason = drmReason,
            videoRepresentations = videoReps.sortedWith(
                compareByDescending<DashRepresentation> { it.track.height }
                    .thenByDescending { it.track.bandwidthBps }
            ),
            audioRepresentations = audioReps.sortedByDescending { it.track.bandwidthBps },
            subtitleTracks = subtitleTracks
        )
    }

    private data class SegTemplate(
        val media: String?,
        val initialization: String?,
        val timescale: Long,
        val duration: Long,
        val startNumber: Int,
        val timelineTimes: MutableList<Long> = mutableListOf()
    )

    private fun buildSegmentUrls(
        effectiveBase: String,
        repId: String,
        repBandwidth: Long,
        durationSec: Double,
        template: SegTemplate?,
        listInit: String?,
        listSegments: List<String>
    ): Pair<String?, List<String>> {
        if (listSegments.isNotEmpty()) {
            val init = listInit?.let { resolveUrl(effectiveBase, it) }
            val segs = listSegments.map { resolveUrl(effectiveBase, it) }
            return init to segs
        }
        if (template != null && !template.media.isNullOrBlank()) {
            val init = template.initialization?.let { raw ->
                resolveUrl(effectiveBase, expandTemplate(raw, repId, repBandwidth, 0, 0L))
            }
            val segs = mutableListOf<String>()
            if (template.timelineTimes.isNotEmpty()) {
                template.timelineTimes.forEachIndexed { idx, timeVal ->
                    val raw = expandTemplate(template.media, repId, repBandwidth, template.startNumber + idx, timeVal)
                    segs.add(resolveUrl(effectiveBase, raw))
                }
            } else if (template.duration > 0L && template.timescale > 0L && durationSec > 0.0) {
                val segLenSec = template.duration.toDouble() / template.timescale.toDouble()
                val count = kotlin.math.ceil(durationSec / segLenSec).toInt().coerceIn(1, 5000)
                for (i in 0 until count) {
                    val number = template.startNumber + i
                    val timeVal = i.toLong() * template.duration
                    val raw = expandTemplate(template.media, repId, repBandwidth, number, timeVal)
                    segs.add(resolveUrl(effectiveBase, raw))
                }
            }
            return init to segs
        }
        // Single-file BaseURL representation
        return null to listOf(effectiveBase)
    }

    private fun expandTemplate(
        template: String,
        repId: String,
        bandwidth: Long,
        number: Int,
        time: Long
    ): String {
        var out = template
            .replace("\$RepresentationID\$", repId)
            .replace("\$Bandwidth\$", bandwidth.toString())
            .replace("\$Time\$", time.toString())
            .replace("\$Number\$", number.toString())

        val formattedNumber = Regex("""\${'$'}Number%0?(\d+)d\${'$'}""")
        out = formattedNumber.replace(out) { m ->
            val width = m.groupValues[1].toIntOrNull() ?: 1
            number.toString().padStart(width, '0')
        }
        return out
    }

    private fun resolveChain(root: String, vararg parts: String?): String {
        var current = root
        for (p in parts) {
            if (!p.isNullOrBlank()) {
                current = resolveUrl(current, p)
            }
        }
        return current
    }

    fun resolveUrl(baseUrl: String, relativeOrAbsolute: String): String {
        val trimmed = relativeOrAbsolute.trim()
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return trimmed
        return runCatching { URI(baseUrl).resolve(trimmed).toString() }.getOrDefault(trimmed)
    }

    internal fun parseIsoDuration(iso: String?): Double {
        if (iso.isNullOrBlank()) return 0.0
        val match = Regex("""PT(?:(\d+(?:\.\d+)?)H)?(?:(\d+(?:\.\d+)?)M)?(?:(\d+(?:\.\d+)?)S)?""").find(iso)
            ?: return 0.0
        val h = match.groupValues[1].toDoubleOrNull() ?: 0.0
        val m = match.groupValues[2].toDoubleOrNull() ?: 0.0
        val s = match.groupValues[3].toDoubleOrNull() ?: 0.0
        return h * 3600.0 + m * 60.0 + s
    }

    private fun readText(parser: XmlPullParser): String {
        val result = StringBuilder()
        if (parser.next() == XmlPullParser.TEXT) {
            result.append(parser.text.orEmpty())
            parser.nextTag()
        }
        return result.toString()
    }
}
