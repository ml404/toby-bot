package common.intro

/**
 * Single source of truth for intro clip rules — the length limits, the
 * `mm:ss` timestamp grammar, and the validation messages.
 *
 * How long an intro may play for is a per-server setting
 * (`INTRO_MAX_DURATION_SECONDS`, read through [IntroGuildPolicy.maxDurationSeconds]).
 * This object owns the bounds that setting lives within: every server gets
 * [DEFAULT_DURATION_SECONDS] until it picks its own value, and no server can
 * go past [MAX_DURATION_SECONDS].
 *
 * Three surfaces need to agree on all three: the web form
 * (`IntroWebService` server-side, `intros.js` client-side), the Discord
 * slash commands (`/setintro`, `/editintro`), and anything that renders a
 * clip back to the user. Before this object existed the rules lived only
 * in `IntroWebService`, which meant Discord had no clip support at all and
 * simply rejected any source longer than the cap.
 *
 * Pure Kotlin with no framework dependencies so both the `web` and
 * `discord-bot` modules can depend on it.
 */
object IntroClip {

    /** Hard ceiling: the longest any server may let an intro play for. */
    const val MAX_DURATION_SECONDS = 30

    /** Shortest limit a server may set. */
    const val MIN_DURATION_SECONDS = 1

    /** The limit a server has until it configures its own. */
    const val DEFAULT_DURATION_SECONDS = 15

    /** Every limit a server is allowed to choose. */
    val DURATION_SECONDS_RANGE: IntRange = MIN_DURATION_SECONDS..MAX_DURATION_SECONDS

    /** A limit in seconds as milliseconds, the unit clips are stored in. */
    fun maxClipDurationMs(maxDurationSeconds: Int): Int = maxDurationSeconds * 1000

    /** Label used wherever an unclipped intro is described. */
    const val FULL_TRACK_LABEL = "full track"

    /** Outcome of parsing a user-supplied timestamp. */
    sealed interface Parsed {
        /** [ms] is null when the field was blank — i.e. "no bound set". */
        data class Ok(val ms: Int?) : Parsed
        data class Invalid(val message: String) : Parsed
    }

    /**
     * Parses `mm:ss`, `mm:ss.s`, or raw (possibly decimal) seconds into
     * milliseconds. Blank/null input parses to `Ok(null)` so callers can
     * treat "field left empty" as "clear this bound".
     *
     * Mirrors `parseTimeInput` in `intros.js`; the two are exercised by
     * matching test suites so the client and server can't drift.
     */
    fun parseTimestamp(raw: String?, fieldLabel: String = "Timestamp"): Parsed {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return Parsed.Ok(null)

        val invalid = Parsed.Invalid("$fieldLabel must look like `mm:ss` or a number of seconds.")

        if (!s.contains(':')) {
            val seconds = s.toDoubleOrNull() ?: return invalid
            if (!seconds.isFinite() || seconds < 0) return invalid
            return Parsed.Ok(Math.round(seconds * 1000).toInt())
        }

        val parts = s.split(':')
        if (parts.size != 2) return invalid
        val minutes = parts[0].toDoubleOrNull() ?: return invalid
        val seconds = parts[1].toDoubleOrNull() ?: return invalid
        if (!minutes.isFinite() || !seconds.isFinite()) return invalid
        if (minutes < 0 || seconds < 0 || seconds >= 60) return invalid
        return Parsed.Ok(Math.round((minutes * 60 + seconds) * 1000).toInt())
    }

    /** Renders milliseconds as `m:ss`, keeping one decimal for sub-second precision. */
    fun format(ms: Int?): String {
        if (ms == null || ms < 0) return ""
        val totalSeconds = ms / 1000.0
        val minutes = (totalSeconds / 60).toInt()
        val seconds = totalSeconds - minutes * 60
        val secondsLabel = if (ms % 1000 == 0) {
            "%02d".format(seconds.toInt())
        } else {
            "%04.1f".format(seconds)
        }
        return "$minutes:$secondsLabel"
    }

    /**
     * Human-readable description of a clip range, e.g. `0:03 – 0:12`,
     * `from 0:03`, `up to 0:12`, or [FULL_TRACK_LABEL] when unclipped.
     */
    fun describe(startMs: Int?, endMs: Int?): String = when {
        startMs == null && endMs == null -> FULL_TRACK_LABEL
        startMs != null && endMs != null -> "${format(startMs)} – ${format(endMs)}"
        startMs != null -> "from ${format(startMs)}"
        else -> "up to ${format(endMs)}"
    }

    /**
     * Validates a clip range against the source duration.
     *
     * - Both null: no clipping. Only reject when the source duration is
     *   known and exceeds the cap.
     * - start/end present: start must be < end, and the span must be
     *   within [maxDurationSeconds].
     * - When [sourceDurationMs] is known, end must be <= it.
     *
     * @param maxDurationSeconds the server's limit, from
     *        [IntroGuildPolicy.maxDurationSeconds].
     * @return an error message, or null when the clip is valid.
     */
    fun validate(startMs: Int?, endMs: Int?, sourceDurationMs: Int?, maxDurationSeconds: Int): String? {
        val maxMs = maxClipDurationMs(maxDurationSeconds)
        if (startMs == null && endMs == null) {
            if (sourceDurationMs != null && sourceDurationMs > maxMs) {
                val seconds = sourceDurationMs / 1000
                return "Video is too long (${seconds}s). Max allowed is ${maxDurationSeconds}s — " +
                    "set a start/end clip to use a longer source."
            }
            return null
        }
        val start = startMs ?: 0
        if (start < 0) return "Start time cannot be negative."
        if (endMs != null) {
            if (endMs <= start) return "End time must be greater than start time."
            if (sourceDurationMs != null && endMs > sourceDurationMs) {
                return "End time exceeds the source duration."
            }
            if (endMs - start > maxMs) {
                return "Clip is too long (${(endMs - start) / 1000}s). Max allowed is ${maxDurationSeconds}s."
            }
        } else if (sourceDurationMs != null) {
            // Only start was provided; the clip runs from start to end of source.
            if (sourceDurationMs - start > maxMs) {
                return "Clip is too long (${(sourceDurationMs - start) / 1000}s). Max allowed is ${maxDurationSeconds}s."
            }
        }
        return null
    }
}
