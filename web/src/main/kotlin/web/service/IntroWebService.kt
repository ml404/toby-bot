package web.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.github.benmanes.caffeine.cache.Caffeine
import common.intro.IntroClip
import common.intro.IntroHealth
import common.intro.IntroLoudness
import common.intro.IntroSlots
import common.logging.DiscordLogger
import common.media.MediaToken
import database.dto.music.MusicDto
import database.dto.user.UserDto
import database.service.guild.ConfigService
import database.service.guild.introMaxDurationSeconds
import database.service.music.MusicFileService
import database.service.user.UserService
import net.dv8tion.jda.api.JDA
import okhttp3.OkHttpClient
import okhttp3.Request
import org.springframework.stereotype.Service
import org.springframework.web.multipart.MultipartFile
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.time.Instant
import java.util.concurrent.TimeUnit

@Service
class IntroWebService(
    private val userService: UserService,
    private val musicFileService: MusicFileService,
    private val jda: JDA,
    private val configService: ConfigService,
) {
    companion object {
        const val MAX_FILE_SIZE = 550 * 1024

        // Canonical values live in common.intro so the web form, the Discord
        // slash commands and intros.js can't drift on the caps. The intro
        // length limit is per guild: see [maxIntroDurationSeconds].
        const val MAX_INTRO_COUNT = IntroSlots.MAX_INTRO_COUNT
        private val objectMapper = ObjectMapper()
        private val logger = DiscordLogger(IntroWebService::class.java)
        // Real ids are 11 chars of this alphabet; the upper bound leaves
        // headroom should YouTube ever lengthen them.
        private val VIDEO_ID_PATTERN = Regex("[A-Za-z0-9_-]{1,20}")
        private val API_KEY_PARAM = Regex("([?&]key=)[^&]+")
    }

    // Caches the Discord-side guild list per access token so rapid navigation
    // (Market -> Leaderboards -> Intros -> ...) doesn't hammer Discord's
    // /users/@me/guilds endpoint and trip a 429, which previously manifested
    // to users as "you share no servers with toby-bot" on otherwise-valid
    // sessions. 60s is short enough that a user leaving/joining a guild
    // recovers on the next navigation, long enough to absorb click-bursts.
    //
    // Keyed on the token itself (in memory, never logged). Expiring writes
    // ensures a stale token fails fresh rather than serving bogus success.
    private val guildListCache = Caffeine.newBuilder()
        .expireAfterWrite(60, TimeUnit.SECONDS)
        .maximumSize(1_000)
        .build<String, List<GuildInfo>>()

    fun getMutualGuilds(accessToken: String): List<GuildInfo> {
        val userGuilds = fetchUserGuildsFromDiscord(accessToken)
        return userGuilds.filter { jda.getGuildById(it.id) != null }
    }

    private fun fetchUserGuildsFromDiscord(accessToken: String): List<GuildInfo> {
        guildListCache.getIfPresent(accessToken)?.let { return it }

        val connection = URL("https://discord.com/api/users/@me/guilds").openConnection() as HttpURLConnection
        connection.setRequestProperty("Authorization", "Bearer $accessToken")
        connection.setRequestProperty("Content-Type", "application/json")

        val status = connection.responseCode
        if (status != 200) {
            // Explicit logging so the next "I share no servers with toby-bot"
            // is diagnosable from the bot's logs alone. Common cases:
            //  401 — token expired; OAuth2 should refresh but may have lagged.
            //  429 — rate-limited; Caffeine cache above should prevent this.
            //  5xx — Discord outage; we degrade to empty and retry next call.
            val body = runCatching {
                (connection.errorStream ?: connection.inputStream).bufferedReader().readText()
            }.getOrDefault("<no body>")
            logger.warn(
                "Discord /users/@me/guilds returned $status; treating as empty guild list. Body: $body"
            )
            return emptyList()
        }

        val body = connection.inputStream.bufferedReader().readText()
        val parsed = objectMapper.readTree(body).map { node ->
            GuildInfo(
                id = node["id"].asText(),
                name = node["name"].asText(),
                iconHash = node["icon"]?.takeUnless { it.isNull }?.asText()
            )
        }
        guildListCache.put(accessToken, parsed)
        return parsed
    }

    fun getGuildName(guildId: Long): String? = jda.getGuildById(guildId)?.name

    fun getGuildMembers(guildId: Long): List<MemberInfo> {
        val guild = jda.getGuildById(guildId) ?: return emptyList()
        return guild.members
            .filter { !it.user.isBot }
            .map {
                MemberInfo(
                    id = it.id,
                    name = it.effectiveName,
                    avatarUrl = it.effectiveAvatarUrl
                )
            }
            .sortedBy { it.name.lowercase() }
    }

    fun isSuperUser(discordId: Long, guildId: Long): Boolean {
        return userService.getUserById(discordId, guildId)?.superUser == true
    }

    fun getIntroCountsForGuilds(discordId: Long, guildIds: List<Long>): Map<Long, Int> {
        return guildIds.associateWith { gid ->
            userService.getUserById(discordId, gid)?.musicDtos?.size ?: 0
        }
    }

    fun getOrCreateUser(discordId: Long, guildId: Long): UserDto {
        return userService.getUserById(discordId, guildId)
            ?: UserDto(discordId = discordId, guildId = guildId).also { userService.createNewUser(it) }
    }

    fun getUserIntros(discordId: Long, guildId: Long): List<IntroViewModel> {
        val user = userService.getUserById(discordId, guildId) ?: return emptyList()
        return user.musicDtos.sortedBy { it.index }.map { dto ->
            val blobBytes = dto.musicBlob
            val blobAsString = blobBytes?.let { String(it) }.orEmpty()
            val blobIsUrl = blobAsString.startsWith("http://") || blobAsString.startsWith("https://")
            val blobIsMissing = blobBytes == null || blobBytes.isEmpty()
            // Salvage path for a corrupt state seen in production: a row
            // saved via the web form ended up with `musicBlob = NULL` while
            // `fileName` held the source URL. When the blob is truly absent
            // (null/empty) but the fileName parses as a URL, treat that URL
            // as the source — the write below heals the blob on the way out.
            // Real file uploads (non-empty blob that doesn't decode to a URL)
            // are left strictly alone; we never replace an MP3 with a URL
            // derived from a URL-shaped fileName.
            val fileNameAsUrl = dto.fileName
                ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            val rawUrl = when {
                blobIsUrl -> blobAsString
                blobIsMissing -> fileNameAsUrl
                else -> null
            }
            val url = rawUrl?.let { canonicaliseShortsUrl(it) }
            var dirty = false
            // Whenever we can resolve a URL for this row, make sure the stored
            // blob matches its canonical form. Covers three cases in one
            // branch: (1) Shorts -> watch?v= canonicalisation, (2) fileName
            // -> blob rescue, (3) blob bytes drifted from canonical for any
            // other reason.
            if (url != null) {
                val newBytes = url.toByteArray()
                val blobAlreadyMatches = blobBytes?.contentEquals(newBytes) == true
                if (!blobAlreadyMatches) {
                    dto.musicBlob = newBytes
                    dto.musicBlobHash = MusicDto.computeHash(newBytes)
                    dirty = true
                    val reason = when {
                        blobIsMissing -> "musicBlob was NULL/empty; rescued URL from fileName ('${dto.fileName}')"
                        rawUrl != url -> "canonicalising Shorts URL '$rawUrl' -> '$url'"
                        else -> "stored blob drifted from canonical; rewriting to '$url'"
                    }
                    logger.info { "Healing intro ${dto.id}: $reason" }
                }
            } else if (blobIsMissing) {
                logger.warn { "Intro ${dto.id} has empty musicBlob and fileName '${dto.fileName}' is not a URL; cannot heal" }
            }
            val displayName = if (url != null && dto.fileName?.startsWith("http") == true) {
                // Legacy record: fileName was stored as the raw URL instead of a title.
                // Look up the video title and lazily migrate the record.
                val title = getYouTubeVideoTitle(url)
                if (title != null) {
                    dto.fileName = title
                    dirty = true
                    logger.info { "Replacing URL-shaped fileName on intro ${dto.id} with title '$title'" }
                } else {
                    logger.info { "No YouTube title available for intro ${dto.id} (url=$url); leaving fileName as URL" }
                }
                title ?: dto.fileName
            } else {
                dto.fileName
            }
            if (dirty) {
                runCatching { musicFileService.updateMusicFile(dto) }
                    .onFailure { e -> logger.error { "Failed to persist lazy-migrated intro ${dto.id}: ${e.message}" } }
            }
            val videoId = url?.let { extractVideoId(it) }
            val thumbnailUrl = videoId?.let { "https://img.youtube.com/vi/$it/mqdefault.jpg" }
            IntroViewModel(
                id = dto.id.orEmpty(),
                index = dto.index,
                fileName = displayName,
                introVolume = dto.introVolume,
                url = url,
                thumbnailUrl = thumbnailUrl,
                videoId = videoId,
                startMs = dto.startMs,
                endMs = dto.endMs,
                enabled = dto.enabled,
                playCount = dto.playCount,
                lastPlayedAt = dto.lastPlayedAt,
                failureCount = dto.failureCount,
                lastFailureReason = dto.lastFailureReason,
                measuredRms = dto.measuredRms
            )
        }
    }

    fun setIntroByUrl(
        discordId: Long,
        guildId: Long,
        url: String,
        volume: Int,
        replaceIndex: Int?,
        startMs: Int?,
        endMs: Int?
    ): String? {
        if (!isValidUrl(url)) return "Invalid URL provided."

        val user = getOrCreateUser(discordId, guildId)
        val existingIntros = user.musicDtos.sortedBy { it.index }

        if (replaceIndex == null && existingIntros.size >= MAX_INTRO_COUNT) {
            return "You already have $MAX_INTRO_COUNT intros. Please select one to replace."
        }

        // Normalise Shorts URLs to the canonical watch form before we do
        // anything with them — YouTube previews and the saved row both embed
        // more reliably from `watch?v=<id>` than from `/shorts/<id>`.
        val normalisedUrl = canonicaliseShortsUrl(url)
        val preview = fetchYouTubePreview(normalisedUrl)
        val sourceDurationMs = preview?.durationSeconds?.let { it * 1000 }

        validateClip(guildId, startMs, endMs, sourceDurationMs)?.let { return it }

        val displayName = preview?.title ?: normalisedUrl
        val urlBytes = normalisedUrl.toByteArray()
        val selectedDto = replaceIndex?.let { idx -> existingIntros.find { it.index == idx } }

        if (selectedDto != null) {
            selectedDto.fileName = displayName
            selectedDto.musicBlob = urlBytes
            selectedDto.musicBlobHash = MusicDto.computeHash(urlBytes)
            selectedDto.introVolume = volume
            selectedDto.startMs = startMs
            selectedDto.endMs = endMs
            musicFileService.updateMusicFile(selectedDto)
        } else {
            // Pre-empt the hash dedupe in createNewMusicFile so we can tell
            // the user *which* slot already holds this URL. Normalise both
            // sides through canonicaliseShortsUrl so a pre-migration
            // `/shorts/ID` row and a fresh `watch?v=ID` save still collide.
            val duplicateSlot = existingIntros.firstOrNull { existing ->
                val existingUrl = existing.musicBlob?.let { String(it) }
                    ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                    ?.let(::canonicaliseShortsUrl)
                existingUrl == normalisedUrl
            }
            if (duplicateSlot != null) {
                return "You already have this intro in slot ${duplicateSlot.index}. Pick that slot to replace it."
            }
            val newIndex = nextFreeIndex(existingIntros)
                ?: return "You already have $MAX_INTRO_COUNT intros. Please select one to replace."
            val newDto = MusicDto(user, newIndex, displayName, volume, urlBytes, startMs, endMs)
            // Safety net for any collision the byte compare misses — the
            // hash check in createNewMusicFile still fires.
            musicFileService.createNewMusicFile(newDto)
                ?: return "You already have this intro in another slot. Pick that slot to replace it."
        }

        return null
    }

    fun setIntroByFile(
        discordId: Long,
        guildId: Long,
        file: MultipartFile,
        volume: Int,
        replaceIndex: Int?,
        startMs: Int?,
        endMs: Int?
    ): String? {
        if (file.isEmpty) return "No file provided."
        if (!file.originalFilename.orEmpty().endsWith(".mp3", ignoreCase = true)) {
            return "Only MP3 files are supported."
        }
        if (file.size > MAX_FILE_SIZE) {
            return "File exceeds maximum size of ${MAX_FILE_SIZE / 1024}KB."
        }

        // Source duration is unknown for uploaded files here — let the client-side
        // preview enforce bounds against the real audio. Clip-length rule still applies.
        validateClip(guildId, startMs, endMs, sourceDurationMs = null)?.let { return it }

        val user = getOrCreateUser(discordId, guildId)
        val existingIntros = user.musicDtos.sortedBy { it.index }

        if (replaceIndex == null && existingIntros.size >= MAX_INTRO_COUNT) {
            return "You already have $MAX_INTRO_COUNT intros. Please select one to replace."
        }

        val fileBytes = file.bytes
        val fileName = sanitizeUploadFileName(file.originalFilename) ?: "intro.mp3"
        val selectedDto = replaceIndex?.let { idx -> existingIntros.find { it.index == idx } }

        if (selectedDto != null) {
            selectedDto.fileName = fileName
            selectedDto.musicBlob = fileBytes
            selectedDto.musicBlobHash = MusicDto.computeHash(fileBytes)
            selectedDto.introVolume = volume
            selectedDto.startMs = startMs
            selectedDto.endMs = endMs
            musicFileService.updateMusicFile(selectedDto)
        } else {
            val newIndex = nextFreeIndex(existingIntros)
                ?: return "You already have $MAX_INTRO_COUNT intros. Please select one to replace."
            val newDto = MusicDto(user, newIndex, fileName, volume, fileBytes, startMs, endMs)
            musicFileService.createNewMusicFile(newDto)
                ?: return "This file already exists as one of your intros."
        }

        return null
    }

    /** The longest an intro may play for in [guildId], as the server has configured it. */
    fun maxIntroDurationSeconds(guildId: Long): Int = configService.introMaxDurationSeconds(guildId)

    /**
     * Validates a clip range against the source duration and the guild's
     * length limit. Delegates to [IntroClip.validate] — the same rules the
     * Discord `/setintro` and `/editintro` flows apply.
     */
    fun validateClip(guildId: Long, startMs: Int?, endMs: Int?, sourceDurationMs: Int?): String? =
        IntroClip.validate(startMs, endMs, sourceDurationMs, maxIntroDurationSeconds(guildId))

    // Shared with the slash-command path via IntroSlots — see there for why
    // occupancy is read from the ids rather than the index column.
    private fun nextFreeIndex(existingIntros: List<MusicDto>): Int? =
        IntroSlots.nextFreeSlot(existingIntros.map { it.id })

    private fun requireOwnedIntro(discordId: Long, guildId: Long, introId: String): String? =
        if (introId.startsWith("${guildId}_${discordId}_")) null
        else "Intro does not belong to you."

    fun deleteIntro(discordId: Long, guildId: Long, introId: String): String? {
        requireOwnedIntro(discordId, guildId, introId)?.let { return it }

        musicFileService.getMusicFileById(introId) ?: return "Intro not found."
        musicFileService.deleteMusicFileById(introId)
        return null
    }

    fun updateIntroVolume(discordId: Long, guildId: Long, introId: String, volume: Int): String? {
        requireOwnedIntro(discordId, guildId, introId)?.let { return it }

        val dto = musicFileService.getMusicFileById(introId) ?: return "Intro not found."
        dto.introVolume = volume.coerceIn(1, 100)
        musicFileService.updateMusicFile(dto)
        return null
    }

    fun updateIntroTimestamps(
        discordId: Long,
        guildId: Long,
        introId: String,
        startMs: Int?,
        endMs: Int?
    ): String? {
        requireOwnedIntro(discordId, guildId, introId)?.let { return it }

        val dto = musicFileService.getMusicFileById(introId) ?: return "Intro not found."
        val sourceDurationMs = run {
            val blobString = dto.musicBlob?.let { String(it) }.orEmpty()
            if (blobString.startsWith("http://") || blobString.startsWith("https://")) {
                fetchYouTubePreview(blobString)?.durationSeconds?.let { it * 1000 }
            } else null
        }
        validateClip(guildId, startMs, endMs, sourceDurationMs)?.let { return it }

        dto.startMs = startMs
        dto.endMs = endMs
        musicFileService.updateMusicFile(dto)
        return null
    }

    /**
     * Switch an intro in or out of the join rotation without deleting it.
     * The row keeps its slot, name, volume, clip and audio.
     */
    fun updateIntroEnabled(discordId: Long, guildId: Long, introId: String, enabled: Boolean): String? {
        requireOwnedIntro(discordId, guildId, introId)?.let { return it }

        val dto = musicFileService.getMusicFileById(introId) ?: return "Intro not found."
        dto.enabled = enabled
        musicFileService.updateMusicFile(dto)
        return null
    }

    fun updateIntroName(discordId: Long, guildId: Long, introId: String, name: String): String? {
        requireOwnedIntro(discordId, guildId, introId)?.let { return it }
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return "Name cannot be empty."
        if (trimmed.length > 200) return "Name is too long (max 200 characters)."

        val dto = musicFileService.getMusicFileById(introId) ?: return "Intro not found."
        dto.fileName = trimmed
        musicFileService.updateMusicFile(dto)
        return null
    }

    /**
     * Reorder the caller's intros to match the supplied id ordering.
     *
     * This moves the intros *between* slots rather than renumbering the slots.
     * It has to: a row's id is `guildId_discordId_slot`, so the slot is part of
     * the primary key and can't be reassigned without deleting and reinserting.
     *
     * The old implementation rewrote the `index` column and left the ids alone,
     * which quietly broke the invariant the rest of the bot relies on. A user
     * who dragged a row could end up holding ids `[_1, _3]` with indexes
     * `[2, 1]`; the next intro they added was allocated slot 3 — free by index,
     * occupied by id — and `createNewMusicFile` merged it straight over the
     * intro already living there. They were told it saved. The other one was
     * gone.
     *
     * So the slots stay exactly where they are and the contents move. Which
     * is what the drag actually means to the person doing it.
     */
    fun reorderIntros(discordId: Long, guildId: Long, orderedIds: List<String>): String? {
        val expectedPrefix = "${guildId}_${discordId}_"
        if (orderedIds.any { !it.startsWith(expectedPrefix) }) return "One or more intros do not belong to you."

        val user = userService.getUserById(discordId, guildId) ?: return "User not found."
        val currentIds = user.musicDtos.map { it.id }.toSet()
        if (orderedIds.toSet() != currentIds) return "Reorder list does not match your intros."

        // Snapshot every intro's content before writing anything: the rows are
        // about to be overwritten with each other's contents, so reading them
        // lazily would copy already-copied data.
        val contentById = orderedIds.associateWith { id ->
            musicFileService.getMusicFileById(id)?.contentSnapshot()
        }
        if (contentById.values.any { it == null }) return "One or more intros could not be read."

        // The slots in play, low to high — the same set before and after, which
        // is what keeps sparse layouts (say [1, 3] after a delete) intact.
        val slots = user.musicDtos.mapNotNull { it.id }.sortedBy { IntroSlots.slotFromId(it) ?: Int.MAX_VALUE }

        slots.zip(orderedIds).forEach { (slotId, wantedId) ->
            if (slotId == wantedId) return@forEach
            val row = musicFileService.getMusicFileById(slotId) ?: return "One or more intros could not be read."
            row.copyContentFrom(contentById.getValue(wantedId)!!)
            // Put `index` back in step with the id while we're here: rows that
            // predate this fix may still carry a drifted value.
            IntroSlots.slotFromId(slotId)?.let { row.index = it }
            musicFileService.updateMusicFile(row)
        }
        return null
    }

    /** Public preview used by the web form to pre-flight a URL. */
    fun fetchYouTubePreview(url: String): YouTubePreview? {
        val videoId = extractVideoId(url) ?: return null
        val apiKey = System.getenv("YOUTUBE_API_KEY")
            ?: return YouTubePreview(
                videoId = videoId,
                title = null,
                thumbnailUrl = "https://img.youtube.com/vi/$videoId/mqdefault.jpg",
                durationSeconds = null
            )
        return try {
            val apiUrl = "https://www.googleapis.com/youtube/v3/videos" +
                "?id=$videoId&part=snippet,contentDetails&key=$apiKey"
            val body = fetchYouTubeDataApi(apiUrl) ?: run {
                logger.warn { "YouTube Data API preview empty response for videoId=$videoId" }
                return YouTubePreview(
                    videoId = videoId,
                    title = null,
                    thumbnailUrl = "https://img.youtube.com/vi/$videoId/mqdefault.jpg",
                    durationSeconds = null
                )
            }
            val item = objectMapper.readTree(body).path("items").firstOrNull() ?: return null
            val snippet = item.path("snippet")
            val title = snippet.path("title").asText().takeIf { it.isNotBlank() }
            val thumb = snippet.path("thumbnails").let {
                it.path("medium").path("url").asText().takeIf { s -> s.isNotBlank() }
                    ?: it.path("default").path("url").asText().takeIf { s -> s.isNotBlank() }
            } ?: "https://img.youtube.com/vi/$videoId/mqdefault.jpg"
            val duration = parseIsoDurationSeconds(item.path("contentDetails").path("duration").asText())
            YouTubePreview(videoId, title, thumb, duration)
        } catch (e: Exception) {
            logger.warn {
                "fetchYouTubePreview failed for videoId=$videoId: ${e::class.simpleName}: ${e.message}"
            }
            YouTubePreview(
                videoId = videoId,
                title = null,
                thumbnailUrl = "https://img.youtube.com/vi/$videoId/mqdefault.jpg",
                durationSeconds = null
            )
        }
    }

    // The YouTube Data API at googleapis.com authenticates by API key, not
    // by source IP, so it doesn't need the YouTube IP-rotation proxy that
    // music streaming uses. Routing it through the proxy was actively
    // harmful in production — the proxy plan only authorises youtube.com
    // CONNECT targets and 407s every googleapis.com call, blanking out
    // every preview title.
    private fun fetchYouTubeDataApi(apiUrl: String): String? {
        val request = Request.Builder().url(apiUrl).build()
        return youtubeApiClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                // Redact the key= query param — this log line ends up in
                // Discord via DiscordLogger, which must never see the API key.
                logger.warn {
                    "YouTube Data API returned HTTP ${response.code} (${response.message}) " +
                        "for ${apiUrl.replace(API_KEY_PARAM, "$1<redacted>")}"
                }
                null
            } else {
                response.body?.string()
            }
        }
    }

    private val youtubeApiClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /**
     * Back-compat helper used by legacy tests. Returns the YouTube video title or null.
     * New code should prefer [fetchYouTubePreview] which also returns thumbnail + duration.
     */
    fun getYouTubeVideoTitle(url: String): String? = fetchYouTubePreview(url)?.title

    private fun extractVideoId(url: String): String? {
        // Exclude `/` from the capture so a trailing slash (e.g. `…/shorts/ID/`)
        // doesn't get baked into the videoId and break the iframe embed URL.
        val regex = Regex("(?<=v=|/videos/|embed/|youtu\\.be/|/v/|/e/|watch\\?v=|&v=|^youtu\\.be/|/shorts/)([^#&?/\\n]+)")
        // The id is interpolated into thumbnail/embed URLs, the template
        // layer and the Data API query string, so reject anything outside
        // the YouTube id alphabet rather than passing exotic characters
        // (quotes, parens, spaces…) into those contexts.
        return regex.find(url)?.value?.takeIf { VIDEO_ID_PATTERN.matches(it) }
    }

    /**
     * Rewrite a `youtube.com/shorts/<id>` URL to its canonical `watch?v=<id>`
     * form. Non-shorts URLs are returned unchanged. Built from the extracted
     * video id rather than a string-level replace so query suffixes (`?si=…`)
     * don't collide with the inserted `?v=`.
     */
    internal fun canonicaliseShortsUrl(url: String): String {
        if (!url.contains("/shorts/", ignoreCase = true)) return url
        val videoId = extractVideoId(url) ?: return url
        return "https://www.youtube.com/watch?v=$videoId"
    }

    private fun isValidUrl(url: String): Boolean {
        return try {
            // http(s) only — URI/URL alone would also accept file:, ftp:,
            // jar: etc., and the saved URL is later fetched by the music
            // player, so any other scheme is a local-resource read primitive.
            val uri = URI(url)
            uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank()
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Browsers send the client-side file name verbatim and some include a
     * full path. Strip directory components, control characters and
     * leading/trailing whitespace before the name is persisted or echoed
     * back, so a crafted name can't smuggle traversal sequences into a
     * later export or a URL shape into the blob-heal logic in
     * [getUserIntros] (which trusts URL-shaped fileNames on blobless rows).
     */
    internal fun sanitizeUploadFileName(raw: String?): String? =
        raw?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.filter { it.code >= 0x20 }
            ?.trim()
            ?.take(255)
            ?.takeIf { it.isNotEmpty() }

    /** Parses ISO-8601 durations like "PT1M3S" or "PT15S" into seconds. Returns null if unparseable. */
    private fun parseIsoDurationSeconds(iso: String?): Int? {
        if (iso.isNullOrBlank()) return null
        val regex = Regex("PT(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?")
        val match = regex.matchEntire(iso) ?: return null
        val (h, m, s) = match.destructured
        return h.toIntOrNull().orZero() * 3600 + m.toIntOrNull().orZero() * 60 + s.toIntOrNull().orZero()
    }

    private fun Int?.orZero(): Int = this ?: 0
}

data class IntroViewModel(
    val id: String,
    val index: Int?,
    val fileName: String?,
    val introVolume: Int?,
    val url: String?,
    val thumbnailUrl: String? = null,
    val videoId: String? = null,
    val startMs: Int? = null,
    val endMs: Int? = null,
    val enabled: Boolean = true,
    val playCount: Int = 0,
    val lastPlayedAt: Instant? = null,
    val failureCount: Int = 0,
    val lastFailureReason: String? = null,
    val measuredRms: Double? = null
) {
    /**
     * What the row's clip badge shows — the actual range (`0:03 – 0:12`)
     * rather than a generic "clip set", so the list is scannable without
     * opening each editor.
     */
    val clipLabel: String get() = IntroClip.describe(startMs, endMs)

    /**
     * Whether this intro's source has failed enough times running to be
     * called dead. Until this existed the page happily listed a link that
     * had been deleted months ago as though it still worked.
     */
    val broken: Boolean get() = IntroHealth.isUnhealthy(failureCount)

    /** Why it stopped loading, in the words of whatever refused to serve it. */
    val brokenReason: String get() = lastFailureReason ?: "Source could not be loaded"

    /** `Played 12×`, or null when it has never played and the zero is noise. */
    val playLabel: String? get() = if (playCount > 0) "Played $playCount×" else null

    /** "quiet source" / "loud source" — context for the volume slider. */
    val loudnessLabel: String? get() = IntroLoudness.describe(measuredRms)

    /**
     * Signed URL for this intro's stored audio, for the row's `<audio>` tag.
     *
     * `/music` can't require a session — lavaplayer fetches it too — so the
     * page mints a token the same way the player does rather than relying on
     * the id alone, which is public. Minted per render, so a tab left open
     * past the token's hour needs a reload before the preview plays.
     */
    val mediaUrl: String get() = MediaToken.urlFor(id)
}

data class GuildInfo(
    val id: String,
    val name: String,
    val iconHash: String?
) {
    val iconUrl: String?
        get() = iconHash?.let { "https://cdn.discordapp.com/icons/$id/$it.png?size=64" }
}

data class MemberInfo(
    val id: String,
    val name: String,
    val avatarUrl: String?
)

data class YouTubePreview(
    val videoId: String,
    val title: String?,
    val thumbnailUrl: String?,
    val durationSeconds: Int?
)
