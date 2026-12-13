package bot.toby.intro

import bot.toby.helpers.HttpHelper
import bot.toby.helpers.URLHelper
import common.intro.IntroClip
import common.logging.DiscordLogger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.dv8tion.jda.api.entities.Message.Attachment
import org.springframework.stereotype.Service

@Service
class IntroValidationService(
    private val httpHelper: HttpHelper,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val logger: DiscordLogger = DiscordLogger.createLogger(this::class.java)
    private val supervisorJob = SupervisorJob()
    private val scope = CoroutineScope(supervisorJob + dispatcher)

    fun isValidAttachment(attachment: Attachment): Boolean =
        attachment.fileExtension == "mp3" && attachment.size <= MAX_FILE_SIZE

    fun isValidUrl(url: String): Boolean = URLHelper.isValidURL(url)

    /**
     * Pulls the optional volume out of a DM reply like
     * `https://www.youtube.com/watch?v=ID 90`.
     *
     * Only a whitespace-separated token that is *entirely* digits counts.
     * The previous `\b(\d{1,3})\b` scan matched digits inside the URL itself,
     * so `https://youtu.be/ID?t=42` silently set the intro to 42% and
     * `...&list=PL9&index=7` set it to 7% — neither of which the user asked
     * for. Either order works (`URL 90` or `90 URL`), since the token has to
     * stand alone to match at all.
     */
    fun parseVolume(content: String): Int? = content
        .split(WHITESPACE)
        .firstOrNull { it.isNotEmpty() && it.length <= 3 && it.all(Char::isDigit) }
        ?.toIntOrNull()
        ?.takeIf { it in 0..100 }

    fun convertShortsUrls(url: String): String = url.replace("/shorts/", "/watch?v=")

    /**
     * Source duration in milliseconds, or null when it can't be determined
     * (non-YouTube URL, API key missing, lookup failure). Callers feed this
     * into [IntroClip.validate]; a null simply relaxes the "end must be
     * within the source" rule, exactly as the web form does for uploads.
     *
     * This fails *open*: a YouTube API blip lets an intro through rather than
     * rejecting every intro until the API recovers. That matches the web
     * form, which has always treated an unavailable preview as "duration
     * unknown".
     */
    suspend fun sourceDurationMs(url: String): Int? = runCatching {
        withContext(dispatcher) { httpHelper.getYouTubeVideoDuration(url) }?.inWholeMilliseconds?.toInt()
    }.onFailure {
        logger.warn { "Could not determine source duration for '$url': ${it::class.simpleName}: ${it.message}" }
    }.getOrNull()

    /**
     * Looks the source duration up once, then defers to the shared
     * [IntroClip] rules so a long video can be accepted when the user clips
     * it — the same behaviour as the web form.
     *
     * @param maxDurationSeconds the guild's intro length limit.
     * @return an error message to show the user, or null when the intro is fine.
     */
    fun validateClipAgainstSource(
        url: String?,
        startMs: Int?,
        endMs: Int?,
        maxDurationSeconds: Int,
        onResult: (String?) -> Unit,
    ) {
        scope.launch {
            val sourceDurationMs = url?.takeIf { it.isNotBlank() }?.let { sourceDurationMs(it) }
            onResult(IntroClip.validate(startMs, endMs, sourceDurationMs, maxDurationSeconds))
        }
    }

    companion object {
        private val WHITESPACE = Regex("\\s+")

        const val MAX_FILE_SIZE = 550 * 1024
        const val MAX_FILE_SIZE_KB = "${MAX_FILE_SIZE / 1024}"
    }
}
