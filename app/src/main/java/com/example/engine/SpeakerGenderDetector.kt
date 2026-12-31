package com.example.engine

import org.json.JSONArray

enum class SpeakerGender(val apiValue: String) {
    MALE("male"),
    FEMALE("female"),
    UNKNOWN("unknown");

    companion object {
        fun fromApiValue(raw: String?): SpeakerGender = when (raw?.trim()?.lowercase()) {
            "male", "m" -> MALE
            "female", "f" -> FEMALE
            else -> UNKNOWN
        }
    }
}

/**
 * Priority-based RPG Maker MV speaker & listener gender resolver:
 * 1. Leading speaker tag in line 1 of `code 401` (`\n<\n[ID]>`, `\nd<\n[ID]>`, `\nt<\n[ID]>`, or `\n<Name>`)
 * 2. Normalized `faceName` from `code 101` (`parameters[0]`, stripping leading/trailing digits)
 * 3. Dynamic `Actors.json` scan (id, name, faceName, profile pronouns + shared face aliases)
 *    merged with the spec dictionary fallback
 * 4. Previous speaker context (`lastSpeakerGender`), defaulting to MALE (narrator/player)
 *    unless explicit female pronouns (`she`/`her`) appear in the line
 * 5. `listenerGender` tracked from a 3-turn rolling window of distinct speakers in the same event
 */
object SpeakerGenderDetector {

    private val SPEAKER_ID_TAG_REGEX = Regex(
        """^\s*\\[nN](?:[dDtT])?<\\[nN]\[(\d+)]>"""
    )
    private val MIXED_SPEAKER_ID_TAG_REGEX = Regex(
        """^\s*\\[nN][dDtT]?<[^>]*\\[nN]\[(\d+)][^>]*>"""
    )
    private val SPEAKER_NAME_TAG_REGEX = Regex(
        """^\s*\\[nN](?:[dDtT])?<([^>\[\]\\]+)>"""
    )
    private val LEADING_DIGITS_REGEX = Regex("""^\d+""")
    private val TRAILING_DIGITS_REGEX = Regex("""\d+$""")
    private val FEMALE_PRONOUN_REGEX = Regex(
        """\b(?:she|her|hers|herself|woman|girl|queen|lady|madam|sister|mother|daughter|wife|princess|mistress|mom|mum)\b""",
        RegexOption.IGNORE_CASE
    )
    private val MALE_PRONOUN_REGEX = Regex(
        """\b(?:he|him|his|himself|man|boy|king|lord|sir|brother|father|son|husband|prince|master|dad)\b""",
        RegexOption.IGNORE_CASE
    )

    val DEFAULT_GENDER_BY_ACTOR_ID: Map<Int, SpeakerGender> = mapOf(
        1 to SpeakerGender.MALE, 2 to SpeakerGender.MALE, 3 to SpeakerGender.FEMALE,
        4 to SpeakerGender.FEMALE, 5 to SpeakerGender.MALE, 7 to SpeakerGender.FEMALE,
        8 to SpeakerGender.MALE, 9 to SpeakerGender.FEMALE, 10 to SpeakerGender.MALE,
        11 to SpeakerGender.MALE, 12 to SpeakerGender.FEMALE, 13 to SpeakerGender.FEMALE,
        14 to SpeakerGender.FEMALE, 15 to SpeakerGender.FEMALE, 16 to SpeakerGender.FEMALE,
        17 to SpeakerGender.MALE, 18 to SpeakerGender.FEMALE, 19 to SpeakerGender.FEMALE,
        20 to SpeakerGender.FEMALE, 21 to SpeakerGender.FEMALE, 22 to SpeakerGender.MALE,
        23 to SpeakerGender.FEMALE, 24 to SpeakerGender.MALE, 25 to SpeakerGender.FEMALE,
        26 to SpeakerGender.MALE, 27 to SpeakerGender.FEMALE, 28 to SpeakerGender.FEMALE,
        29 to SpeakerGender.FEMALE, 30 to SpeakerGender.MALE, 31 to SpeakerGender.MALE,
        32 to SpeakerGender.FEMALE, 33 to SpeakerGender.MALE, 34 to SpeakerGender.FEMALE,
        35 to SpeakerGender.FEMALE, 36 to SpeakerGender.FEMALE, 37 to SpeakerGender.MALE,
        38 to SpeakerGender.MALE, 39 to SpeakerGender.FEMALE, 40 to SpeakerGender.MALE,
        41 to SpeakerGender.MALE, 42 to SpeakerGender.FEMALE, 44 to SpeakerGender.FEMALE,
        45 to SpeakerGender.MALE, 46 to SpeakerGender.MALE, 47 to SpeakerGender.MALE,
        48 to SpeakerGender.MALE, 49 to SpeakerGender.FEMALE, 50 to SpeakerGender.MALE,
        51 to SpeakerGender.MALE, 53 to SpeakerGender.MALE, 54 to SpeakerGender.FEMALE,
        55 to SpeakerGender.FEMALE, 56 to SpeakerGender.FEMALE, 57 to SpeakerGender.MALE,
        58 to SpeakerGender.MALE, 59 to SpeakerGender.FEMALE, 60 to SpeakerGender.MALE,
        61 to SpeakerGender.FEMALE, 62 to SpeakerGender.MALE, 63 to SpeakerGender.MALE,
        64 to SpeakerGender.MALE, 65 to SpeakerGender.MALE, 66 to SpeakerGender.MALE,
        67 to SpeakerGender.FEMALE, 68 to SpeakerGender.FEMALE, 69 to SpeakerGender.FEMALE,
        70 to SpeakerGender.FEMALE, 71 to SpeakerGender.FEMALE, 72 to SpeakerGender.MALE,
        73 to SpeakerGender.FEMALE, 74 to SpeakerGender.MALE, 75 to SpeakerGender.MALE,
        77 to SpeakerGender.FEMALE, 79 to SpeakerGender.MALE, 80 to SpeakerGender.MALE,
        81 to SpeakerGender.FEMALE, 82 to SpeakerGender.MALE, 83 to SpeakerGender.FEMALE,
        84 to SpeakerGender.MALE, 85 to SpeakerGender.MALE, 86 to SpeakerGender.MALE,
        87 to SpeakerGender.FEMALE, 88 to SpeakerGender.FEMALE, 89 to SpeakerGender.FEMALE,
        90 to SpeakerGender.MALE, 91 to SpeakerGender.FEMALE, 92 to SpeakerGender.FEMALE,
        93 to SpeakerGender.FEMALE, 94 to SpeakerGender.MALE, 95 to SpeakerGender.MALE,
        96 to SpeakerGender.MALE, 97 to SpeakerGender.MALE, 98 to SpeakerGender.MALE,
        99 to SpeakerGender.FEMALE, 100 to SpeakerGender.MALE, 101 to SpeakerGender.FEMALE,
        102 to SpeakerGender.FEMALE, 103 to SpeakerGender.MALE, 104 to SpeakerGender.MALE,
        105 to SpeakerGender.MALE, 106 to SpeakerGender.MALE, 107 to SpeakerGender.MALE,
        108 to SpeakerGender.MALE, 110 to SpeakerGender.MALE, 111 to SpeakerGender.FEMALE,
        112 to SpeakerGender.MALE, 113 to SpeakerGender.MALE, 114 to SpeakerGender.FEMALE,
        115 to SpeakerGender.FEMALE, 116 to SpeakerGender.FEMALE, 117 to SpeakerGender.MALE,
        118 to SpeakerGender.MALE, 119 to SpeakerGender.MALE, 120 to SpeakerGender.FEMALE,
        121 to SpeakerGender.FEMALE, 122 to SpeakerGender.FEMALE, 123 to SpeakerGender.FEMALE,
        124 to SpeakerGender.MALE, 125 to SpeakerGender.FEMALE, 126 to SpeakerGender.FEMALE,
        127 to SpeakerGender.FEMALE, 129 to SpeakerGender.MALE, 130 to SpeakerGender.MALE,
        131 to SpeakerGender.MALE, 150 to SpeakerGender.MALE, 151 to SpeakerGender.FEMALE,
        153 to SpeakerGender.MALE,
        // Generic actor groups (Cultist, Goblin, Orc, Bandit, Mercenary, Beggar, Tribesman)
        190 to SpeakerGender.MALE, 191 to SpeakerGender.MALE, 192 to SpeakerGender.MALE,
        193 to SpeakerGender.MALE, 194 to SpeakerGender.MALE, 195 to SpeakerGender.MALE,
        196 to SpeakerGender.MALE, 197 to SpeakerGender.MALE, 198 to SpeakerGender.MALE
    )

    val DEFAULT_GENDER_BY_FACE_KEY: Map<String, SpeakerGender> = mapOf(
        "jack" to SpeakerGender.MALE, "marcus" to SpeakerGender.MALE,
        "thomas" to SpeakerGender.MALE, "dave" to SpeakerGender.MALE,
        "giron" to SpeakerGender.MALE, "rick" to SpeakerGender.MALE,
        "lucius" to SpeakerGender.MALE, "john" to SpeakerGender.MALE,
        "dazan" to SpeakerGender.MALE, "dasan" to SpeakerGender.MALE,
        "eric" to SpeakerGender.MALE, "francis" to SpeakerGender.MALE,
        "roderic" to SpeakerGender.MALE, "karl" to SpeakerGender.MALE,
        "ulf" to SpeakerGender.MALE, "bjorn" to SpeakerGender.MALE,
        "mira" to SpeakerGender.FEMALE, "frisha" to SpeakerGender.FEMALE,
        "emily" to SpeakerGender.FEMALE, "kate" to SpeakerGender.FEMALE,
        "claire" to SpeakerGender.FEMALE, "lyvia" to SpeakerGender.FEMALE,
        "arianna" to SpeakerGender.FEMALE, "witch" to SpeakerGender.FEMALE,
        "tia" to SpeakerGender.FEMALE, "katherin" to SpeakerGender.FEMALE,
        "penny" to SpeakerGender.FEMALE, "anya" to SpeakerGender.FEMALE,
        "verena" to SpeakerGender.FEMALE, "bianca" to SpeakerGender.FEMALE,
        "shanna" to SpeakerGender.FEMALE, "raaisha" to SpeakerGender.FEMALE,
        "yasmine" to SpeakerGender.FEMALE, "julia" to SpeakerGender.FEMALE,
        "natasha" to SpeakerGender.FEMALE, "hiba" to SpeakerGender.FEMALE,
        "ophilia" to SpeakerGender.FEMALE, "sabrina" to SpeakerGender.FEMALE,
        "melissa" to SpeakerGender.FEMALE, "elynea" to SpeakerGender.FEMALE,
        "liandra" to SpeakerGender.FEMALE, "athia" to SpeakerGender.FEMALE,
        "sophie" to SpeakerGender.FEMALE, "helena" to SpeakerGender.FEMALE,
        "carmen" to SpeakerGender.FEMALE, "elisabeth" to SpeakerGender.FEMALE,
        "lilly" to SpeakerGender.FEMALE, "tessa" to SpeakerGender.FEMALE
    )

    val DEFAULT_GENDER_BY_NAME_KEY: Map<String, SpeakerGender> = DEFAULT_GENDER_BY_FACE_KEY + mapOf(
        // Male named speakers & roles
        "brigand" to SpeakerGender.MALE, "guard" to SpeakerGender.MALE,
        "goblin" to SpeakerGender.MALE, "mercenary" to SpeakerGender.MALE,
        "soldier" to SpeakerGender.MALE, "bandit" to SpeakerGender.MALE,
        "goblin archer" to SpeakerGender.MALE, "orc" to SpeakerGender.MALE,
        "hunter" to SpeakerGender.MALE, "nobleman" to SpeakerGender.MALE,
        "muscular brigand" to SpeakerGender.MALE, "cultist" to SpeakerGender.MALE,
        "rogue" to SpeakerGender.MALE, "brute" to SpeakerGender.MALE,
        "elder" to SpeakerGender.MALE, "king" to SpeakerGender.MALE,
        "coachman" to SpeakerGender.MALE, "special force" to SpeakerGender.MALE,
        "farmer" to SpeakerGender.MALE, "horse trader" to SpeakerGender.MALE,
        "goblin scout" to SpeakerGender.MALE, "beggar" to SpeakerGender.MALE,
        "monk" to SpeakerGender.MALE, "tomak" to SpeakerGender.MALE,
        "scorial" to SpeakerGender.MALE, "frank" to SpeakerGender.MALE,
        "logan" to SpeakerGender.MALE, "milord" to SpeakerGender.MALE,
        "mayor" to SpeakerGender.MALE,
        // Female named speakers & roles
        "queen" to SpeakerGender.FEMALE, "vilina" to SpeakerGender.FEMALE,
        "woman" to SpeakerGender.FEMALE, "female orc" to SpeakerGender.FEMALE,
        "maid" to SpeakerGender.FEMALE, "wanita" to SpeakerGender.FEMALE
    )

    val DEFAULT_REGISTRY: GenderRegistry = GenderRegistry(
        byActorId = DEFAULT_GENDER_BY_ACTOR_ID,
        byFaceKey = DEFAULT_GENDER_BY_FACE_KEY,
        byName = DEFAULT_GENDER_BY_NAME_KEY,
        actorFaceKey = emptyMap()
    )

    fun normalizeFaceName(rawFace: String): String {
        if (rawFace.isBlank()) return ""
        return rawFace
            .trim()
            .replace(LEADING_DIGITS_REGEX, "")
            .replace(TRAILING_DIGITS_REGEX, "")
            .lowercase()
    }

    fun normalizeName(rawName: String): String =
        rawName.trim().lowercase()

    data class GenderRegistry(
        val byActorId: Map<Int, SpeakerGender>,
        val byFaceKey: Map<String, SpeakerGender>,
        val byName: Map<String, SpeakerGender>,
        val actorFaceKey: Map<Int, String>
    ) {
        fun lookupActorId(id: Int): SpeakerGender? {
            byActorId[id]?.let { if (it != SpeakerGender.UNKNOWN) return it }
            val faceKey = actorFaceKey[id]
            if (!faceKey.isNullOrEmpty()) {
                byFaceKey[faceKey]?.let { if (it != SpeakerGender.UNKNOWN) return it }
            }
            return null
        }

        fun lookupFace(rawFace: String?): SpeakerGender? {
            val key = normalizeFaceName(rawFace.orEmpty())
            if (key.isEmpty()) return null
            return byFaceKey[key]?.takeIf { it != SpeakerGender.UNKNOWN }
        }

        fun lookupName(rawName: String?): SpeakerGender? {
            val key = normalizeName(rawName.orEmpty())
            if (key.isEmpty()) return null
            byName[key]?.let { if (it != SpeakerGender.UNKNOWN) return it }
            val faceStyle = normalizeFaceName(key)
            return byFaceKey[faceStyle]?.takeIf { it != SpeakerGender.UNKNOWN }
        }

        companion object {
            /**
             * Builds a merged registry from a dynamic `Actors.json` payload plus the spec
             * dictionary fallback. Dynamic pronoun signals from `profile` and shared `faceName`
             * aliases extend support automatically to other RPG Maker MV games.
             */
            fun fromActorsJson(rawJson: String?): GenderRegistry {
                val actorMap = DEFAULT_GENDER_BY_ACTOR_ID.toMutableMap()
                val faceMap = DEFAULT_GENDER_BY_FACE_KEY.toMutableMap()
                val nameMap = DEFAULT_GENDER_BY_NAME_KEY.toMutableMap()
                val actorFace = mutableMapOf<Int, String>()

                if (rawJson.isNullOrBlank()) {
                    return GenderRegistry(actorMap, faceMap, nameMap, actorFace)
                }

                val array = try {
                    JSONArray(rawJson)
                } catch (_: Exception) {
                    return GenderRegistry(actorMap, faceMap, nameMap, actorFace)
                }

                // Pass 1: collect actor faces and explicit profile pronoun hints
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optInt("id", -1)
                    if (id <= 0) continue

                    val name = obj.optString("name", "").trim()
                    val faceName = obj.optString("faceName", "").trim()
                    val profile = obj.optString("profile", "").trim()
                    val faceKey = normalizeFaceName(faceName)
                    if (faceKey.isNotEmpty()) {
                        actorFace[id] = faceKey
                    }

                    val inferredFromProfile = inferGenderFromText(profile)
                    val resolved = inferredFromProfile
                        ?: DEFAULT_GENDER_BY_ACTOR_ID[id]
                        ?: faceKey.takeIf { it.isNotEmpty() }?.let { faceMap[it] }
                        ?: name.takeIf { it.isNotEmpty() }?.let { nameMap[normalizeName(it)] }

                    if (resolved != null && resolved != SpeakerGender.UNKNOWN) {
                        actorMap[id] = resolved
                        if (name.isNotEmpty()) {
                            val nKey = normalizeName(name)
                            if (inferredFromProfile != null || !nameMap.containsKey(nKey)) {
                                nameMap[nKey] = resolved
                            }
                        }
                        if (faceKey.isNotEmpty()) {
                            if (inferredFromProfile != null || !faceMap.containsKey(faceKey)) {
                                faceMap[faceKey] = resolved
                            }
                        }
                    }
                }

                // Pass 2: propagate shared faceName genders to alias actors lacking explicit entries
                for ((id, faceKey) in actorFace) {
                    if (!actorMap.containsKey(id)) {
                        faceMap[faceKey]?.let { actorMap[id] = it }
                    }
                }

                return GenderRegistry(
                    byActorId = actorMap,
                    byFaceKey = faceMap,
                    byName = nameMap,
                    actorFaceKey = actorFace
                )
            }
        }
    }

    data class ResolvedTurn(
        val speakerKey: String,
        val speakerGender: SpeakerGender,
        val listenerGender: SpeakerGender
    )

    private data class TurnRecord(
        val speakerKey: String,
        val gender: SpeakerGender
    )

    /**
     * Tracks speaker/listener turns within a single RPG Maker event `list`.
     */
    class EventGenderTracker(
        private val registry: GenderRegistry = DEFAULT_REGISTRY
    ) {
        private val window = ArrayDeque<TurnRecord>()
        private var lastSpeakerGender: SpeakerGender = SpeakerGender.UNKNOWN

        fun resolveDialogueTurn(
            rawFirstLine: String,
            fullDialogueText: String,
            faceName: String?
        ): ResolvedTurn {
            val idMatch = SPEAKER_ID_TAG_REGEX.find(rawFirstLine)
            val mixedIdMatch = if (idMatch == null) MIXED_SPEAKER_ID_TAG_REGEX.find(rawFirstLine) else null
            val nameMatch = if (idMatch == null && mixedIdMatch == null) SPEAKER_NAME_TAG_REGEX.find(rawFirstLine) else null
            val faceKey = normalizeFaceName(faceName.orEmpty())

            var speakerKey = ""
            var speakerGender: SpeakerGender? = null

            // Priority 1: leading speaker tag in line 1
            if (idMatch != null) {
                val actorId = idMatch.groupValues[1].toIntOrNull()
                if (actorId != null) {
                    speakerKey = "actor:$actorId"
                    speakerGender = registry.lookupActorId(actorId)
                }
            } else if (mixedIdMatch != null) {
                val actorId = mixedIdMatch.groupValues[1].toIntOrNull()
                if (actorId != null) {
                    speakerKey = "actor:$actorId"
                    speakerGender = registry.lookupActorId(actorId)
                }
                if (speakerGender == null) {
                    val roleName = mixedIdMatch.value
                        .substringAfter('<', "")
                        .substringBeforeLast('>', "")
                        .replace(Regex("""\\[nN]\[\d+]"""), " ")
                        .trim()
                    if (roleName.isNotEmpty()) {
                        speakerGender = registry.lookupName(roleName)
                        if (speakerKey.isEmpty()) speakerKey = "name:${normalizeName(roleName)}"
                    }
                }
            } else if (nameMatch != null) {
                val literalName = nameMatch.groupValues[1].trim()
                if (literalName.isNotEmpty()) {
                    speakerKey = "name:${normalizeName(literalName)}"
                    speakerGender = registry.lookupName(literalName)
                }
            }

            // Priority 2 & 3: normalized faceName from code 101 + Actors.json aliases
            if (speakerGender == null && faceKey.isNotEmpty()) {
                if (speakerKey.isEmpty()) speakerKey = "face:$faceKey"
                speakerGender = registry.lookupFace(faceKey)
            }

            // Priority 4: previous speaker context or male narrator default unless explicit she/her
            val resolvedSpeaker = speakerGender ?: run {
                val explicitInText = inferGenderFromText(fullDialogueText)
                when {
                    explicitInText == SpeakerGender.FEMALE && speakerKey.isEmpty() -> SpeakerGender.MALE
                    faceKey.isEmpty() && speakerKey.isEmpty() -> {
                        if (lastSpeakerGender != SpeakerGender.UNKNOWN) lastSpeakerGender else SpeakerGender.MALE
                    }
                    lastSpeakerGender != SpeakerGender.UNKNOWN -> lastSpeakerGender
                    else -> SpeakerGender.MALE
                }
            }

            if (speakerKey.isEmpty()) {
                speakerKey = if (faceKey.isNotEmpty()) "face:$faceKey" else "narrator"
            }

            // Priority 5: listener is the most recent DISTINCT speaker in the 3-turn rolling window
            val listenerGender = window
                .lastOrNull { it.speakerKey != speakerKey && it.gender != SpeakerGender.UNKNOWN }
                ?.gender
                ?: SpeakerGender.UNKNOWN

            if (speakerKey != "narrator") {
                lastSpeakerGender = resolvedSpeaker
                window.addLast(TurnRecord(speakerKey, resolvedSpeaker))
                while (window.size > 3) {
                    window.removeFirst()
                }
            } else if (lastSpeakerGender == SpeakerGender.UNKNOWN) {
                lastSpeakerGender = SpeakerGender.MALE
            }

            return ResolvedTurn(
                speakerKey = speakerKey,
                speakerGender = resolvedSpeaker,
                listenerGender = listenerGender
            )
        }

        fun resolveChoiceGender(): ResolvedTurn {
            val listener = window
                .lastOrNull { it.gender != SpeakerGender.UNKNOWN && it.speakerKey != "actor:1" }
                ?.gender
                ?: SpeakerGender.UNKNOWN
            return ResolvedTurn(
                speakerKey = "choice:player",
                speakerGender = SpeakerGender.MALE,
                listenerGender = listener
            )
        }
    }

    internal fun inferGenderFromText(text: String): SpeakerGender? {
        if (text.isBlank()) return null
        val femaleHits = FEMALE_PRONOUN_REGEX.findAll(text).count()
        val maleHits = MALE_PRONOUN_REGEX.findAll(text).count()
        return when {
            femaleHits > maleHits && femaleHits > 0 -> SpeakerGender.FEMALE
            maleHits > femaleHits && maleHits > 0 -> SpeakerGender.MALE
            else -> null
        }
    }
}
