package com.example.engine

import com.example.data.GlossaryEntry
import com.example.data.GlossaryGender

/**
 * Curated offline RPG Maker MV/MZ terminology and UI dictionary (420+ unique entries).
 * Used strictly for instant whole-line exact matching in the independent local translator
 * (never mid-sentence masking). User-imported `.txt` glossary entries always take higher
 * priority and override built-in terms.
 */
object BuiltInRpgGlossary {

    val entries: List<GlossaryEntry> by lazy {
        val seen = HashSet<String>(RAW_TERMS.size)
        val unique = ArrayList<GlossaryEntry>(RAW_TERMS.size)
        for ((source, arabic, gender) in RAW_TERMS) {
            val key = source.trim().lowercase()
            if (seen.add(key)) {
                unique.add(
                    GlossaryEntry(
                        key = source,
                        originalName = source,
                        arabicName = arabic,
                        gender = gender,
                        hasAl = arabic.trim().startsWith("ال")
                    )
                )
            }
        }
        unique
    }

    /**
     * Merges user glossary entries with the built-in RPG glossary.
     * User entries ALWAYS override built-in entries (case-insensitive key or originalName).
     */
    fun mergeWithUser(
        userGlossary: List<GlossaryEntry>,
        includeBuiltIn: Boolean
    ): List<GlossaryEntry> {
        if (!includeBuiltIn) return userGlossary
        if (userGlossary.isEmpty()) return entries

        val userKeysLower = buildSet {
            for (item in userGlossary) {
                add(item.key.trim().lowercase())
                val orig = item.originalName.trim().lowercase()
                if (orig.isNotEmpty()) add(orig)
            }
        }
        val filteredBuiltIn = entries.filter { item ->
            item.key.trim().lowercase() !in userKeysLower &&
                item.originalName.trim().lowercase() !in userKeysLower
        }
        return userGlossary + filteredBuiltIn
    }

    /**
     * High-risk ambiguous RPG terms where machine translators often pick the wrong sense in
     * system menus/buttons (e.g., "Save" -> "إنقاذ", "Continue" -> "سيرة ذاتية").
     * Applied strictly in system/UI contexts — NEVER forced inside story dialogue.
     */
    val CONTEXT_SENSITIVE_SYSTEM_TERMS: Map<String, String> = linkedMapOf(
        "save" to "حفظ",
        "load" to "تحميل",
        "continue" to "استئناف",
        "resume" to "استئناف",
        "back" to "رجوع",
        "close" to "إغلاق",
        "equip" to "تجهيز",
        "item" to "عنصر",
        "skill" to "مهارة",
        "escape" to "هروب",
        "guard" to "دفاع"
    )

    private val UI_CONTEXT_MARKERS = listOf(
        "system.",
        "terms.",
        "command",
        "button",
        "menu",
        "ui.",
        "header",
        "title",
        "label"
    )

    private val DIALOGUE_CONTEXT_MARKERS = listOf(
        "dialogue",
        "scroll",
        "comment",
        "speaker",
        "story",
        "choice",
        "message",
        "txt.line"
    )

    /**
     * Returns true when [fileName] or [contextTag] identifies a system menu, command, or UI label
     * where context-sensitive RPG terms (Save=حفظ, Continue=استئناف, etc.) should be enforced.
     */
    fun isSystemOrUiContext(fileName: String?, contextTag: String?): Boolean {
        val tagLower = contextTag?.trim()?.lowercase().orEmpty()
        if (tagLower.isNotEmpty()) {
            if (DIALOGUE_CONTEXT_MARKERS.any { it in tagLower }) {
                return false
            }
            if (UI_CONTEXT_MARKERS.any { tagLower.startsWith(it) || it in tagLower }) {
                return true
            }
        }
        val base = fileName?.let { RpgmJsonParser.normalizeBaseName(it) }.orEmpty()
        return base == "system"
    }

    /**
     * Builds a concise disambiguation instruction block for AI engines (Gemini/OpenAI)
     * when translating system/UI entries or mixed RPG Maker files.
     */
    fun buildDisambiguationPromptNote(
        fileName: String?,
        items: List<com.example.data.ExtractedEntry> = emptyList()
    ): String {
        val hasSystemOrUi = isSystemOrUiContext(fileName, null) ||
            items.any { isSystemOrUiContext(fileName, it.contextTag) }
        return if (hasSystemOrUi) {
            "RPG SYSTEM/UI TERMINOLOGY DISAMBIGUATION (strictly for System.json menus, UI labels, and commands — NEVER force inside story dialogue): " +
                "Save = حفظ (NOT إنقاذ), Load = تحميل, Continue/Resume = استئناف (NOT سيرة ذاتية), " +
                "Back = رجوع, Close = إغلاق, Equip = تجهيز, Item = عنصر, Skill = مهارة, Escape = هروب, Guard = دفاع. " +
                "Inside story dialogue keep natural context (e.g., \"Save me!\" = \"أنقذني!\")."
        } else {
            "CONTEXTUAL RPG DISAMBIGUATION: Only use menu meanings (Save=حفظ, Continue=استئناف, Back=رجوع, Close=إغلاق, Equip=تجهيز, Item=عنصر, Skill=مهارة, Escape=هروب, Guard=دفاع) for isolated UI/command labels; inside story dialogue translate naturally by context (e.g., \"Save me!\" = \"أنقذني!\")."
        }
    }

    /**
     * Looks up a whole line (ignoring leading/trailing whitespace and simple outer punctuation)
     * in the merged glossary. Useful for instant zero-latency translation of UI commands,
     * battle labels, items, and exact user `.txt` entries.
     */
    fun translateExactPhrase(
        input: String,
        mergedGlossary: List<GlossaryEntry>,
        localizePunctuation: Boolean = true,
        fileName: String? = null,
        contextTag: String? = null
    ): String? {
        if (input.isBlank()) return null
        val leadingWs = input.takeWhile { it.isWhitespace() }
        val trailingWs = input.takeLastWhile { it.isWhitespace() }
        val core = input.trim()
        if (core.isEmpty() || core.startsWith("\\")) return null

        val inSystemOrUi = isSystemOrUiContext(fileName, contextTag)
        val normalizedLower = core.lowercase()

        // Explicit user-supplied glossary entries always take precedence over defaults.
        // Only consult built-in context-sensitive overrides when in a System/UI context.
        val lookup = HashMap<String, String>(mergedGlossary.size)
        for (entry in mergedGlossary) {
            val k = entry.originalName.ifBlank { entry.key }.trim()
            val v = entry.arabicName.trim()
            if (k.isNotEmpty() && v.isNotEmpty() && !k.startsWith("\\")) {
                lookup.putIfAbsent(k.lowercase(), v)
            }
        }

        // Prevent ambiguous single-word UI meanings from hijacking story dialogue lines.
        val isAmbiguousWord = normalizedLower in CONTEXT_SENSITIVE_SYSTEM_TERMS
        if (isAmbiguousWord && !inSystemOrUi && contextTag != null) {
            // Only honor if a non-default explicit translation exists in user glossary
            val candidate = lookup[normalizedLower]
            val builtInDefault = entries.firstOrNull { it.originalName.equals(core, ignoreCase = true) }?.arabicName
            if (candidate == null || candidate == builtInDefault) {
                return null
            }
        }

        // Exact core match
        lookup[normalizedLower]?.let { return "$leadingWs$it$trailingWs" }
        if (inSystemOrUi) {
            CONTEXT_SENSITIVE_SYSTEM_TERMS[normalizedLower]?.let { return "$leadingWs$it$trailingWs" }
        }

        // Core match stripping simple trailing punctuation (., !, ?, :, ...)
        val strippedTrailing = core.trimEnd('.', '!', '?', ':', '…')
        if (strippedTrailing.isNotEmpty() && strippedTrailing.length < core.length) {
            val strippedLower = strippedTrailing.lowercase()
            if (strippedLower in CONTEXT_SENSITIVE_SYSTEM_TERMS && !inSystemOrUi) {
                return null
            }
            val suffix = core.substring(strippedTrailing.length)
            val localizedSuffix = if (localizePunctuation) {
                suffix
                    .replace("?", "؟")
                    .replace(";", "؛")
                    .replace(",", "،")
            } else {
                suffix
            }
            lookup[strippedLower]?.let {
                return "$leadingWs$it$localizedSuffix$trailingWs"
            }
            if (inSystemOrUi) {
                CONTEXT_SENSITIVE_SYSTEM_TERMS[strippedLower]?.let {
                    return "$leadingWs$it$localizedSuffix$trailingWs"
                }
            }
        }

        return null
    }

    private data class RawTerm(
        val source: String,
        val arabic: String,
        val gender: GlossaryGender = GlossaryGender.UNKNOWN
    )

    private val RAW_TERMS: List<RawTerm> = listOf(
        // Main Menu & System
        RawTerm("New Game", "لعبة جديدة"),
        RawTerm("Continue", "استئناف"),
        RawTerm("Options", "الإعدادات"),
        RawTerm("Settings", "الإعدادات"),
        RawTerm("Load Game", "تحميل لعبة"),
        RawTerm("Save Game", "حفظ اللعبة"),
        RawTerm("Title Screen", "شاشة العنوان"),
        RawTerm("To Title", "إلى العنوان"),
        RawTerm("Return to Title", "العودة إلى العنوان"),
        RawTerm("Game End", "إنهاء اللعبة"),
        RawTerm("Shutdown", "إغلاق"),
        RawTerm("Quit", "خروج"),
        RawTerm("Quit Game", "خروج من اللعبة"),
        RawTerm("Exit", "خروج"),
        RawTerm("Save", "حفظ"),
        RawTerm("Load", "تحميل"),
        RawTerm("Auto Save", "حفظ تلقائي"),
        RawTerm("Quick Save", "حفظ سريع"),
        RawTerm("Quick Load", "تحميل سريع"),
        RawTerm("Save File", "ملف حفظ"),
        RawTerm("Overwrite Save", "استبدال ملف الحفظ"),
        RawTerm("Delete Save", "حذف الحفظ"),
        RawTerm("No Save Data", "لا توجد بيانات حفظ"),
        RawTerm("Cancel", "إلغاء"),
        RawTerm("Back", "رجوع"),
        RawTerm("Return", "عودة"),
        RawTerm("Close", "إغلاق"),
        RawTerm("Confirm", "تأكيد"),
        RawTerm("Apply", "تطبيق"),
        RawTerm("Reset", "إعادة تعيين"),
        RawTerm("Default", "افتراضي"),
        RawTerm("OK", "حسناً"),
        RawTerm("Okay", "حسناً"),
        RawTerm("Yes", "نعم"),
        RawTerm("No", "لا"),
        RawTerm("On", "تشغيل"),
        RawTerm("Off", "إيقاف"),
        RawTerm("Enabled", "مفعّل"),
        RawTerm("Disabled", "معطّل"),
        RawTerm("File", "ملف"),
        RawTerm("Slot", "خانة"),
        RawTerm("Always Dash", "الجري الدائم"),
        RawTerm("Command Remember", "تذكر الأمر"),
        RawTerm("Touch UI", "واجهة اللمس"),
        RawTerm("Fullscreen", "ملء الشاشة"),
        RawTerm("Windowed", "نافذة"),
        RawTerm("Master Volume", "مستوى الصوت الرئيسي"),
        RawTerm("BGM Volume", "مستوى الموسيقى"),
        RawTerm("BGS Volume", "مستوى أصوات الخلفية"),
        RawTerm("ME Volume", "مستوى المقاطع الموسيقية"),
        RawTerm("SE Volume", "مستوى المؤثرات الصوتية"),
        RawTerm("Voice Volume", "مستوى الأصوات"),
        RawTerm("Volume", "مستوى الصوت"),
        RawTerm("Audio", "الصوت"),
        RawTerm("Sound", "الصوت"),
        RawTerm("Music", "الموسيقى"),
        RawTerm("Mute", "كتم الصوت"),
        RawTerm("Text Speed", "سرعة النص"),
        RawTerm("Language", "اللغة"),
        RawTerm("Difficulty", "الصعوبة"),
        RawTerm("Story Mode", "وضع القصة"),
        RawTerm("Easy", "سهل"),
        RawTerm("Normal", "عادي"),
        RawTerm("Hard", "صعب"),
        RawTerm("Nightmare", "كابوس"),
        RawTerm("Controls", "التحكم"),
        RawTerm("Keyboard", "لوحة المفاتيح"),
        RawTerm("Gamepad", "يد التحكم"),
        RawTerm("Credits", "الشكر والتقدير"),
        RawTerm("Play Time", "وقت اللعب"),
        RawTerm("Location", "الموقع"),
        RawTerm("Gold", "الذهب"),
        RawTerm("Money", "المال"),
        RawTerm("Currency", "العملة"),
        RawTerm("Score", "النقاط"),
        RawTerm("Rank", "الرتبة"),
        RawTerm("Progress", "التقدم"),
        RawTerm("Victory", "انتصار"),
        RawTerm("Defeat", "هزيمة"),
        RawTerm("Game Over", "انتهت اللعبة"),
        RawTerm("Level Up", "ارتقاء المستوى"),
        RawTerm("Obtained", "تم الحصول على"),
        RawTerm("Found", "تم العثور على"),
        RawTerm("Received", "تم استلام"),
        RawTerm("Gained", "تم اكتساب"),
        RawTerm("Lost", "فُقد"),
        RawTerm("Loading", "جارٍ التحميل"),
        RawTerm("Saving", "جارٍ الحفظ"),
        RawTerm("Press Any Key", "اضغط أي زر"),
        RawTerm("Press Start", "اضغط ابدأ"),
        RawTerm("New", "جديد"),
        RawTerm("Updated", "محدّث"),
        RawTerm("Unlocked", "مفتوح"),
        RawTerm("Unavailable", "غير متاح"),
        RawTerm("Coming Soon", "قريباً"),

        // In-Game Menu Categories
        RawTerm("Menu", "القائمة"),
        RawTerm("Item", "عنصر"),
        RawTerm("Items", "الأدوات"),
        RawTerm("Key Item", "أداة مهمة"),
        RawTerm("Key Items", "الأدوات المهمة"),
        RawTerm("Valuables", "المقتنيات الثمينة"),
        RawTerm("Skill", "مهارة"),
        RawTerm("Skills", "المهارات"),
        RawTerm("Abilities", "القدرات"),
        RawTerm("Special", "خاص"),
        RawTerm("Magic", "سحر"),
        RawTerm("Spells", "التعاويذ"),
        RawTerm("Equip", "تجهيز"),
        RawTerm("Equipment", "المعدات"),
        RawTerm("Status", "الحالة"),
        RawTerm("Profile", "الملف الشخصي"),
        RawTerm("Formation", "التشكيل"),
        RawTerm("Party", "الفريق"),
        RawTerm("Members", "الأعضاء"),
        RawTerm("Inventory", "الحقيبة"),
        RawTerm("Bag", "الحقيبة"),
        RawTerm("Storage", "المخزن"),
        RawTerm("Stash", "المستودع"),
        RawTerm("Quest", "مهمة"),
        RawTerm("Quests", "المهام"),
        RawTerm("Main Quest", "المهمة الرئيسية"),
        RawTerm("Side Quest", "مهمة جانبية"),
        RawTerm("Quest Log", "سجل المهام"),
        RawTerm("Objectives", "الأهداف"),
        RawTerm("Journal", "اليوميات"),
        RawTerm("Diary", "المذكرات"),
        RawTerm("Notes", "الملاحظات"),
        RawTerm("Codex", "الموسوعة"),
        RawTerm("Bestiary", "سجل الوحوش"),
        RawTerm("Achievements", "الإنجازات"),
        RawTerm("Gallery", "المعرض"),
        RawTerm("Map", "الخريطة"),
        RawTerm("World Map", "خريطة العالم"),
        RawTerm("Mini Map", "الخريطة المصغرة"),
        RawTerm("Fast Travel", "سفر سريع"),
        RawTerm("Teleport", "انتقال فوري"),
        RawTerm("Craft", "صناعة"),
        RawTerm("Crafting", "الصناعة"),
        RawTerm("Recipe", "وصفة"),
        RawTerm("Recipes", "الوصفات"),
        RawTerm("Alchemy", "الخيمياء"),
        RawTerm("Upgrade", "ترقية"),
        RawTerm("Enhance", "تعزيز"),
        RawTerm("Forge", "صياغة"),
        RawTerm("Optimize", "تحسين تلقائي"),
        RawTerm("Sort", "ترتيب"),
        RawTerm("Filter", "تصفية"),
        RawTerm("Search", "بحث"),
        RawTerm("All", "الكل"),
        RawTerm("None", "لا شيء"),
        RawTerm("Clear", "إزالة"),
        RawTerm("Remove", "إزالة"),
        RawTerm("Discard", "التخلص من"),
        RawTerm("Drop", "إسقاط"),
        RawTerm("Unequip", "نزع التجهيز"),
        RawTerm("Use", "استخدام"),
        RawTerm("Inspect", "فحص"),
        RawTerm("Examine", "فحص"),
        RawTerm("Equip All", "تجهيز الكل"),
        RawTerm("Remove All", "إزالة الكل"),
        RawTerm("Select", "اختيار"),
        RawTerm("Change", "تغيير"),
        RawTerm("Swap", "تبديل"),
        RawTerm("Details", "التفاصيل"),
        RawTerm("Description", "الوصف"),
        RawTerm("Effects", "التأثيرات"),
        RawTerm("Requirements", "المتطلبات"),

        // Battle Commands & Messages
        RawTerm("Fight", "قتال"),
        RawTerm("Battle", "معركة"),
        RawTerm("Combat", "قتال"),
        RawTerm("Attack", "هجوم"),
        RawTerm("Heavy Attack", "هجوم ثقيل"),
        RawTerm("Quick Attack", "هجوم سريع"),
        RawTerm("Double Attack", "هجوم مزدوج"),
        RawTerm("Guard", "دفاع"),
        RawTerm("Defend", "دفاع"),
        RawTerm("Brace", "استعداد للدفاع"),
        RawTerm("Escape", "هروب"),
        RawTerm("Run", "هروب"),
        RawTerm("Run Away", "الهروب"),
        RawTerm("Flee", "فرار"),
        RawTerm("Retreat", "تراجع"),
        RawTerm("Surrender", "استسلام"),
        RawTerm("Wait", "انتظار"),
        RawTerm("Pass", "تمرير الدور"),
        RawTerm("Skip", "تخطي"),
        RawTerm("Auto Battle", "قتال تلقائي"),
        RawTerm("Repeat", "تكرار"),
        RawTerm("Critical", "ضربة حرجة"),
        RawTerm("Critical Hit", "ضربة حرجة"),
        RawTerm("Weakness", "نقطة ضعف"),
        RawTerm("Resist", "مقاومة"),
        RawTerm("Immune", "حصين"),
        RawTerm("Miss", "أخطأ"),
        RawTerm("Missed", "أخطأ الهدف"),
        RawTerm("Evade", "تفادي"),
        RawTerm("Evaded", "تم التفادي"),
        RawTerm("Dodge", "تفادي"),
        RawTerm("Blocked", "تم الصد"),
        RawTerm("Parry", "صد"),
        RawTerm("Counter", "هجوم مضاد"),
        RawTerm("Reflect", "انعكاس"),
        RawTerm("Absorb", "امتصاص"),
        RawTerm("Damage", "ضرر"),
        RawTerm("No Damage", "بلا ضرر"),
        RawTerm("Heal", "شفاء"),
        RawTerm("Restore", "استعادة"),
        RawTerm("Recover", "استعادة"),
        RawTerm("Cure", "علاج"),
        RawTerm("Revive", "إنعاش"),
        RawTerm("Resurrect", "إحياء"),
        RawTerm("Buff", "تعزيز"),
        RawTerm("Debuff", "إضعاف"),
        RawTerm("Dispel", "إزالة السحر"),
        RawTerm("Summon", "استدعاء"),
        RawTerm("Scan", "استكشاف"),
        RawTerm("Steal", "سرقة"),
        RawTerm("Charge", "شحن"),
        RawTerm("Focus", "تركيز"),
        RawTerm("Taunt", "استفزاز"),
        RawTerm("Target", "الهدف"),
        RawTerm("Self", "النفس"),
        RawTerm("One Ally", "حليف واحد"),
        RawTerm("One Enemy", "عدو واحد"),
        RawTerm("All Enemies", "جميع الأعداء"),
        RawTerm("All Allies", "جميع الحلفاء"),
        RawTerm("Random Enemy", "عدو عشوائي"),
        RawTerm("Ally", "حليف"),
        RawTerm("Allies", "الحلفاء"),
        RawTerm("Enemy", "عدو"),
        RawTerm("Enemies", "الأعداء"),
        RawTerm("Boss", "الزعيم"),
        RawTerm("Ambush", "كمين"),
        RawTerm("Preemptive Strike", "ضربة استباقية"),
        RawTerm("Turn", "دور"),
        RawTerm("Round", "جولة"),
        RawTerm("Wave", "موجة"),
        RawTerm("Battle Start", "بداية المعركة"),
        RawTerm("You Won", "لقد انتصرت"),
        RawTerm("You Lost", "لقد هُزمت"),
        RawTerm("Escaped Safely", "تم الهروب بأمان"),
        RawTerm("Cannot Escape", "لا يمكن الهروب"),
        RawTerm("Out of MP", "نفد السحر"),
        RawTerm("Not Enough Gold", "الذهب غير كافٍ"),
        RawTerm("Not Enough Items", "الأدوات غير كافية"),
        RawTerm("Inventory Full", "الحقيبة ممتلئة"),

        // Stats & Attributes
        RawTerm("Level", "المستوى"),
        RawTerm("Lv", "المستوى"),
        RawTerm("EXP", "الخبرة"),
        RawTerm("Experience", "الخبرة"),
        RawTerm("Next Level", "المستوى التالي"),
        RawTerm("To Next Level", "للمستوى التالي"),
        RawTerm("Max HP", "أقصى صحة"),
        RawTerm("Max MP", "أقصى سحر"),
        RawTerm("HP", "الصحة"),
        RawTerm("Health", "الصحة"),
        RawTerm("MP", "السحر"),
        RawTerm("Mana", "الطاقة السحرية"),
        RawTerm("TP", "الطاقة"),
        RawTerm("Stamina", "التحمّل"),
        RawTerm("Energy", "الطاقة"),
        RawTerm("STR", "القوة"),
        RawTerm("Strength", "القوة"),
        RawTerm("ATK", "الهجوم"),
        RawTerm("DEF", "الدفاع"),
        RawTerm("Defense", "الدفاع"),
        RawTerm("MAT", "الهجوم السحري"),
        RawTerm("MDF", "الدفاع السحري"),
        RawTerm("INT", "الذكاء"),
        RawTerm("Intelligence", "الذكاء"),
        RawTerm("WIS", "الحكمة"),
        RawTerm("Wisdom", "الحكمة"),
        RawTerm("AGI", "الرشاقة"),
        RawTerm("Agility", "الرشاقة"),
        RawTerm("DEX", "البراعة"),
        RawTerm("VIT", "الحيوية"),
        RawTerm("LUK", "الحظ"),
        RawTerm("Luck", "الحظ"),
        RawTerm("Speed", "السرعة"),
        RawTerm("Evasion", "التفادي"),
        RawTerm("Accuracy", "الدقة"),
        RawTerm("Hit Rate", "معدل الإصابة"),
        RawTerm("Critical Rate", "معدل الضربة الحرجة"),
        RawTerm("Power", "القوة"),
        RawTerm("Range", "المدى"),
        RawTerm("Cost", "التكلفة"),
        RawTerm("Weight", "الوزن"),
        RawTerm("Durability", "المتانة"),
        RawTerm("Class", "الفئة"),
        RawTerm("Job", "المهنة"),
        RawTerm("Title", "اللقب"),
        RawTerm("Element", "العنصر"),
        RawTerm("Trait", "سمة"),
        RawTerm("Traits", "السمات"),

        // Equipment Slots & Gear
        RawTerm("Weapon", "سلاح"),
        RawTerm("Weapons", "الأسلحة"),
        RawTerm("Main Hand", "اليد الرئيسية"),
        RawTerm("Off Hand", "اليد الثانوية"),
        RawTerm("Armor", "درع"),
        RawTerm("Armors", "الدروع"),
        RawTerm("Shield", "ترس"),
        RawTerm("Helm", "خوذة"),
        RawTerm("Helmet", "خوذة"),
        RawTerm("Hat", "قبعة"),
        RawTerm("Head", "الرأس"),
        RawTerm("Body", "الجسد"),
        RawTerm("Chest Armor", "درع الصدر"),
        RawTerm("Accessory", "ملحق"),
        RawTerm("Accessories", "الملحقات"),
        RawTerm("Sword", "سيف"),
        RawTerm("Great Sword", "سيف عظيم"),
        RawTerm("Short Sword", "سيف قصير"),
        RawTerm("Long Sword", "سيف طويل"),
        RawTerm("Fire Sword", "سيف النار"),
        RawTerm("Ice Sword", "سيف الجليد"),
        RawTerm("Iron Sword", "سيف حديدي"),
        RawTerm("Steel Sword", "سيف فولاذي"),
        RawTerm("Silver Sword", "سيف فضي"),
        RawTerm("Katana", "كاتانا"),
        RawTerm("Blade", "نصل"),
        RawTerm("Dagger", "خنجر"),
        RawTerm("Knife", "سكين"),
        RawTerm("Axe", "فأس"),
        RawTerm("Battle Axe", "فأس قتال"),
        RawTerm("Hammer", "مطرقة"),
        RawTerm("Mace", "صولجان حربي"),
        RawTerm("Spear", "رمح"),
        RawTerm("Lance", "حربة"),
        RawTerm("Bow", "قوس"),
        RawTerm("Crossbow", "نشّاب"),
        RawTerm("Arrow", "سهم"),
        RawTerm("Arrows", "سهام"),
        RawTerm("Staff", "عصا سحرية"),
        RawTerm("Wand", "صولجان"),
        RawTerm("Book", "كتاب"),
        RawTerm("Spellbook", "كتاب تعاويذ"),
        RawTerm("Ring", "خاتم"),
        RawTerm("Necklace", "قلادة"),
        RawTerm("Amulet", "تميمة"),
        RawTerm("Charm", "تعويذة"),
        RawTerm("Bracelet", "سوار"),
        RawTerm("Belt", "حزام"),
        RawTerm("Boots", "حذاء"),
        RawTerm("Shoes", "حذاء"),
        RawTerm("Gloves", "قفازات"),
        RawTerm("Gauntlets", "قفازات حديدية"),
        RawTerm("Cloak", "عباءة"),
        RawTerm("Cape", "رداء كتفي"),
        RawTerm("Robe", "رداء"),
        RawTerm("Leather Armor", "درع جلدي"),
        RawTerm("Chain Mail", "درع حلقي"),
        RawTerm("Iron Armor", "درع حديدي"),
        RawTerm("Steel Armor", "درع فولاذي"),
        RawTerm("Key", "مفتاح"),
        RawTerm("Master Key", "مفتاح رئيسي"),
        RawTerm("Iron Key", "مفتاح حديدي"),
        RawTerm("Golden Key", "مفتاح ذهبي"),
        RawTerm("Lockpick", "أداة فتح أقفال"),
        RawTerm("Torch", "مشعل"),
        RawTerm("Lantern", "فانوس"),
        RawTerm("Compass", "بوصلة"),
        RawTerm("Rope", "حبل"),
        RawTerm("Tent", "خيمة"),
        RawTerm("Shovel", "مجرفة"),
        RawTerm("Pickaxe", "معول"),

        // Consumables, Materials & Loot
        RawTerm("Potion", "جرعة"),
        RawTerm("Healing Potion", "جرعة شفاء"),
        RawTerm("Small Potion", "جرعة صغيرة"),
        RawTerm("Hi-Potion", "جرعة متقدمة"),
        RawTerm("Mega Potion", "جرعة كبرى"),
        RawTerm("Magic Water", "ماء سحري"),
        RawTerm("Mana Potion", "جرعة سحر"),
        RawTerm("Elixir", "إكسير"),
        RawTerm("Antidote", "ترياق"),
        RawTerm("Eye Drops", "قطرة عين"),
        RawTerm("Phoenix Down", "ريشة إحياء"),
        RawTerm("Herb", "عشبة"),
        RawTerm("Medicinal Herb", "عشبة طبية"),
        RawTerm("Bandage", "ضمادة"),
        RawTerm("Food", "طعام"),
        RawTerm("Bread", "خبز"),
        RawTerm("Apple", "تفاحة"),
        RawTerm("Meat", "لحم"),
        RawTerm("Fish", "سمك"),
        RawTerm("Cheese", "جبن"),
        RawTerm("Water", "ماء"),
        RawTerm("Tea", "شاي"),
        RawTerm("Coffee", "قهوة"),
        RawTerm("Treasure", "كنز"),
        RawTerm("Chest", "صندوق"),
        RawTerm("Treasure Chest", "صندوق كنز"),
        RawTerm("Reward", "مكافأة"),
        RawTerm("Loot", "غنائم"),
        RawTerm("Gem", "جوهرة"),
        RawTerm("Ruby", "ياقوت"),
        RawTerm("Sapphire", "ياقوت أزرق"),
        RawTerm("Emerald", "زمرد"),
        RawTerm("Diamond", "ألماس"),
        RawTerm("Crystal", "بلورة"),
        RawTerm("Ore", "خام"),
        RawTerm("Iron", "حديد"),
        RawTerm("Steel", "فولاذ"),
        RawTerm("Silver", "فضة"),
        RawTerm("Wood", "خشب"),
        RawTerm("Stone", "حجر"),
        RawTerm("Leather", "جلد"),
        RawTerm("Cloth", "قماش"),
        RawTerm("Coin", "عملة"),
        RawTerm("Coins", "عملات"),
        RawTerm("Letter", "رسالة"),
        RawTerm("Scroll", "لفافة"),
        RawTerm("Relic", "أثر قديم"),
        RawTerm("Artifact", "تحفة أثرية"),
        RawTerm("Shard", "شظية"),
        RawTerm("Feather", "ريشة"),

        // Status Effects
        RawTerm("Poison", "سم"),
        RawTerm("Poisoned", "مسموم"),
        RawTerm("Toxic", "سام"),
        RawTerm("Blind", "عمى"),
        RawTerm("Blinded", "أعمى"),
        RawTerm("Silence", "صمت"),
        RawTerm("Silenced", "صامت"),
        RawTerm("Sleep", "نوم"),
        RawTerm("Asleep", "نائم"),
        RawTerm("Paralyze", "شلل"),
        RawTerm("Paralyzed", "مشلول"),
        RawTerm("Stun", "إذهال"),
        RawTerm("Stunned", "مذهول"),
        RawTerm("Confuse", "ارتباك"),
        RawTerm("Confused", "مرتبك"),
        RawTerm("Burn", "حرق"),
        RawTerm("Burning", "محترق"),
        RawTerm("Freeze", "تجميد"),
        RawTerm("Frozen", "متجمد"),
        RawTerm("Shock", "صعق"),
        RawTerm("Bleed", "نزيف"),
        RawTerm("Bleeding", "ينزف"),
        RawTerm("Curse", "لعنة"),
        RawTerm("Cursed", "ملعون"),
        RawTerm("Petrify", "تحجّر"),
        RawTerm("Weak", "ضعيف"),
        RawTerm("Slow", "بطء"),
        RawTerm("Haste", "تسارع"),
        RawTerm("Regeneration", "تجدد"),
        RawTerm("Invincible", "لا يُقهر"),
        RawTerm("Knocked Out", "مغمى عليه"),
        RawTerm("Unconscious", "فاقد للوعي"),
        RawTerm("Dead", "ميت"),
        RawTerm("Alive", "حي"),
        RawTerm("Healthy", "سليم"),
        RawTerm("Injured", "مصاب"),
        RawTerm("Exhausted", "منهك"),
        RawTerm("Hungry", "جائع"),

        // Elements
        RawTerm("Fire", "نار"),
        RawTerm("Flame", "لهب"),
        RawTerm("Ice", "جليد"),
        RawTerm("Frost", "صقيع"),
        RawTerm("Thunder", "رعد"),
        RawTerm("Lightning", "برق"),
        RawTerm("Earth", "أرض"),
        RawTerm("Rock", "صخر"),
        RawTerm("Wind", "رياح"),
        RawTerm("Storm", "عاصفة"),
        RawTerm("Light", "نور"),
        RawTerm("Holy", "مقدس"),
        RawTerm("Dark", "ظلام"),
        RawTerm("Darkness", "ظلام"),
        RawTerm("Shadow", "ظل"),
        RawTerm("Physical", "جسدي"),
        RawTerm("Arcane", "سحر باطني"),
        RawTerm("Nature", "طبيعة"),

        // Shops & Economy
        RawTerm("Shop", "متجر"),
        RawTerm("Store", "متجر"),
        RawTerm("Market", "سوق"),
        RawTerm("Buy", "شراء"),
        RawTerm("Sell", "بيع"),
        RawTerm("Trade", "تجارة"),
        RawTerm("Barter", "مقايضة"),
        RawTerm("Possession", "في الحوزة"),
        RawTerm("Owned", "مملوك"),
        RawTerm("In Stock", "متوفر"),
        RawTerm("Price", "السعر"),
        RawTerm("Quantity", "الكمية"),
        RawTerm("Amount", "المبلغ"),
        RawTerm("Total", "المجموع"),
        RawTerm("Free", "مجاني"),
        RawTerm("Discount", "خصم"),
        RawTerm("Sold Out", "نفدت الكمية"),
        RawTerm("Inn", "نُزل"),
        RawTerm("Tavern", "حانة"),
        RawTerm("Guild Hall", "مقر النقابة"),
        RawTerm("Bank", "البنك"),
        RawTerm("Rest", "استراحة"),
        RawTerm("Stay the Night", "المبيت لليلة"),

        // Roles, NPCs & Creatures
        RawTerm("Hero", "البطل", GlossaryGender.MALE),
        RawTerm("Knight", "فارس", GlossaryGender.MALE),
        RawTerm("Warrior", "محارب", GlossaryGender.MALE),
        RawTerm("Paladin", "فارس مقدس", GlossaryGender.MALE),
        RawTerm("Mage", "ساحر", GlossaryGender.MALE),
        RawTerm("Wizard", "ساحر", GlossaryGender.MALE),
        RawTerm("Sorcerer", "مشعوذ", GlossaryGender.MALE),
        RawTerm("Healer", "معالج", GlossaryGender.MALE),
        RawTerm("Cleric", "رجل دين", GlossaryGender.MALE),
        RawTerm("Monk", "راهب", GlossaryGender.MALE),
        RawTerm("Archer", "رامي", GlossaryGender.MALE),
        RawTerm("Hunter", "صياد", GlossaryGender.MALE),
        RawTerm("Ranger", "جوال", GlossaryGender.MALE),
        RawTerm("Thief", "لص", GlossaryGender.MALE),
        RawTerm("Rogue", "محتال", GlossaryGender.MALE),
        RawTerm("Assassin", "مغتال", GlossaryGender.MALE),
        RawTerm("Mercenary", "مرتزق", GlossaryGender.MALE),
        RawTerm("Soldier", "جندي", GlossaryGender.MALE),
        RawTerm("Captain", "قائد", GlossaryGender.MALE),
        RawTerm("Commander", "قائد عام", GlossaryGender.MALE),
        RawTerm("General", "جنرال", GlossaryGender.MALE),
        RawTerm("Watchman", "حارس", GlossaryGender.MALE),
        RawTerm("King", "ملك", GlossaryGender.MALE),
        RawTerm("Queen", "ملكة", GlossaryGender.FEMALE),
        RawTerm("Prince", "أمير", GlossaryGender.MALE),
        RawTerm("Princess", "أميرة", GlossaryGender.FEMALE),
        RawTerm("Noble", "نبيل", GlossaryGender.MALE),
        RawTerm("Mayor", "العمدة", GlossaryGender.MALE),
        RawTerm("Elder", "الشيخ", GlossaryGender.MALE),
        RawTerm("Villager", "قروي", GlossaryGender.MALE),
        RawTerm("Citizen", "مواطن", GlossaryGender.MALE),
        RawTerm("Merchant", "تاجر", GlossaryGender.MALE),
        RawTerm("Trader", "تاجر", GlossaryGender.MALE),
        RawTerm("Shopkeeper", "صاحب المتجر", GlossaryGender.MALE),
        RawTerm("Blacksmith", "حداد", GlossaryGender.MALE),
        RawTerm("Innkeeper", "صاحب النُزل", GlossaryGender.MALE),
        RawTerm("Bartender", "صاحب الحانة", GlossaryGender.MALE),
        RawTerm("Traveler", "مسافر", GlossaryGender.MALE),
        RawTerm("Stranger", "غريب", GlossaryGender.MALE),
        RawTerm("Scholar", "عالم", GlossaryGender.MALE),
        RawTerm("Alchemist", "خيميائي", GlossaryGender.MALE),
        RawTerm("Sailor", "بحار", GlossaryGender.MALE),
        RawTerm("Farmer", "مزارع", GlossaryGender.MALE),
        RawTerm("Dragon", "تنين"),
        RawTerm("Monster", "وحش"),
        RawTerm("Beast", "وحش ضارٍ"),
        RawTerm("Slime", "سلايم"),
        RawTerm("Goblin", "غوبلن"),
        RawTerm("Orc", "أورك"),
        RawTerm("Troll", "غول"),
        RawTerm("Skeleton", "هيكل عظمي"),
        RawTerm("Zombie", "زومبي"),
        RawTerm("Ghost", "شبح"),
        RawTerm("Phantom", "طيف"),
        RawTerm("Vampire", "مصاص دماء"),
        RawTerm("Wolf", "ذئب"),
        RawTerm("Bear", "دب"),
        RawTerm("Spider", "عنكبوت"),
        RawTerm("Bat", "خفاش"),
        RawTerm("Serpent", "أفعى"),
        RawTerm("Bandit", "قاطع طريق"),

        // Locations & Directions
        RawTerm("Village", "قرية"),
        RawTerm("Town", "بلدة"),
        RawTerm("City", "مدينة"),
        RawTerm("Capital", "العاصمة"),
        RawTerm("Kingdom", "مملكة"),
        RawTerm("Empire", "إمبراطورية"),
        RawTerm("Castle", "قلعة"),
        RawTerm("Fortress", "حصن"),
        RawTerm("Tower", "برج"),
        RawTerm("Ruins", "أطلال"),
        RawTerm("Forest", "غابة"),
        RawTerm("Woods", "أحراش"),
        RawTerm("Swamp", "مستنقع"),
        RawTerm("Desert", "صحراء"),
        RawTerm("Plains", "سهول"),
        RawTerm("Cave", "كهف"),
        RawTerm("Cavern", "مغارة"),
        RawTerm("Mine", "منجم"),
        RawTerm("Dungeon", "سرداب"),
        RawTerm("Crypt", "قبو"),
        RawTerm("Mountain", "جبل"),
        RawTerm("Volcano", "بركان"),
        RawTerm("Valley", "وادٍ"),
        RawTerm("River", "نهر"),
        RawTerm("Lake", "بحيرة"),
        RawTerm("Ocean", "محيط"),
        RawTerm("Beach", "شاطئ"),
        RawTerm("Island", "جزيرة"),
        RawTerm("Harbor", "ميناء"),
        RawTerm("Port", "ميناء"),
        RawTerm("Temple", "معبد"),
        RawTerm("Shrine", "مزار"),
        RawTerm("Church", "كنيسة"),
        RawTerm("Academy", "أكاديمية"),
        RawTerm("Library", "مكتبة"),
        RawTerm("Guild", "النقابة"),
        RawTerm("Barracks", "الثكنات"),
        RawTerm("Prison", "سجن"),
        RawTerm("Camp", "مخيم"),
        RawTerm("House", "منزل"),
        RawTerm("Cabin", "كوخ"),
        RawTerm("Mansion", "قصر"),
        RawTerm("Room", "غرفة"),
        RawTerm("Hall", "قاعة"),
        RawTerm("Corridor", "ممر"),
        RawTerm("Basement", "القبو"),
        RawTerm("Attic", "العلية"),
        RawTerm("Roof", "السطح"),
        RawTerm("Courtyard", "الفناء"),
        RawTerm("Garden", "حديقة"),
        RawTerm("Square", "الساحة"),
        RawTerm("Street", "شارع"),
        RawTerm("Alley", "زقاق"),
        RawTerm("Road", "طريق"),
        RawTerm("Path", "مسار"),
        RawTerm("Door", "باب"),
        RawTerm("Locked Door", "باب مقفل"),
        RawTerm("Secret Door", "باب سري"),
        RawTerm("Gate", "بوابة"),
        RawTerm("Bridge", "جسر"),
        RawTerm("Stairs", "درج"),
        RawTerm("North", "شمال"),
        RawTerm("South", "جنوب"),
        RawTerm("East", "شرق"),
        RawTerm("West", "غرب"),
        RawTerm("Upstairs", "الطابق العلوي"),
        RawTerm("Downstairs", "الطابق السفلي"),
        RawTerm("Inside", "في الداخل"),
        RawTerm("Outside", "في الخارج"),

        // Common Short Dialogue Replies & Interactions
        RawTerm("Hello", "مرحباً"),
        RawTerm("Hi", "أهلاً"),
        RawTerm("Hey", "مهلاً"),
        RawTerm("Greetings", "تحياتي"),
        RawTerm("Welcome", "أهلاً وسهلاً"),
        RawTerm("Welcome back", "مرحباً بعودتك"),
        RawTerm("Goodbye", "وداعاً"),
        RawTerm("Farewell", "إلى اللقاء"),
        RawTerm("Bye", "وداعاً"),
        RawTerm("See you", "أراك قريباً"),
        RawTerm("See you later", "أراك لاحقاً"),
        RawTerm("See you soon", "أراك قريباً"),
        RawTerm("Thank you", "شكراً لك"),
        RawTerm("Thanks", "شكراً"),
        RawTerm("You are welcome", "على الرحب والسعة"),
        RawTerm("Please", "من فضلك"),
        RawTerm("Sorry", "آسف"),
        RawTerm("Excuse me", "معذرة"),
        RawTerm("Pardon", "عفواً"),
        RawTerm("Hold on", "تمهّل"),
        RawTerm("Stop", "توقف"),
        RawTerm("Stay back", "ابتعد"),
        RawTerm("Leave", "مغادرة"),
        RawTerm("Stay", "البقاء"),
        RawTerm("Go", "انطلق"),
        RawTerm("Let's go", "هيا بنا"),
        RawTerm("Come on", "هيا"),
        RawTerm("Come here", "تعال إلى هنا"),
        RawTerm("Follow me", "اتبعني"),
        RawTerm("Hurry up", "أسرع"),
        RawTerm("Be quiet", "اهدأ"),
        RawTerm("Listen", "استمع"),
        RawTerm("Look", "انظر"),
        RawTerm("Watch out", "احذر"),
        RawTerm("Help", "مساعدة"),
        RawTerm("Help me", "ساعدني"),
        RawTerm("Save me", "أنقذني"),
        RawTerm("Talk", "تحدث"),
        RawTerm("Ask", "اسأل"),
        RawTerm("Answer", "أجب"),
        RawTerm("Read", "قراءة"),
        RawTerm("Open", "فتح"),
        RawTerm("Knock", "طرق"),
        RawTerm("Push", "دفع"),
        RawTerm("Pull", "سحب"),
        RawTerm("Take", "أخذ"),
        RawTerm("Give", "إعطاء"),
        RawTerm("Enter", "دخول"),
        RawTerm("Locked", "مقفل"),
        RawTerm("It is locked", "إنه مقفل"),
        RawTerm("Empty", "فارغ"),
        RawTerm("It is empty", "إنه فارغ"),
        RawTerm("Nothing", "لا شيء"),
        RawTerm("Nothing here", "لا يوجد شيء هنا"),
        RawTerm("Unknown", "غير معروف"),
        RawTerm("Warning", "تحذير"),
        RawTerm("Danger", "خطر"),
        RawTerm("Error", "خطأ"),
        RawTerm("Success", "نجاح"),
        RawTerm("Failed", "فشل"),
        RawTerm("Completed", "مكتمل"),
        RawTerm("Complete", "اكتمل"),
        RawTerm("Quest Complete", "اكتملت المهمة"),
        RawTerm("New Quest", "مهمة جديدة"),
        RawTerm("Of course", "بالطبع"),
        RawTerm("Certainly", "بالتأكيد"),
        RawTerm("Exactly", "بالضبط"),
        RawTerm("Agreed", "موافق"),
        RawTerm("Maybe", "ربما"),
        RawTerm("Perhaps", "لعلّه"),
        RawTerm("Not yet", "ليس بعد"),
        RawTerm("Not now", "ليس الآن"),
        RawTerm("Never", "أبداً"),
        RawTerm("Never mind", "لا بأس"),
        RawTerm("No problem", "لا مشكلة"),
        RawTerm("I see", "فهمت"),
        RawTerm("Understood", "مفهوم"),
        RawTerm("I understand", "أنا أفهم"),
        RawTerm("I do not know", "لا أعرف"),
        RawTerm("Good luck", "حظاً موفقاً"),
        RawTerm("Be careful", "كن حذراً"),
        RawTerm("Take care", "اعتنِ بنفسك"),
        RawTerm("Good morning", "صباح الخير"),
        RawTerm("Good afternoon", "مساء الخير"),
        RawTerm("Good evening", "مساء الخير"),
        RawTerm("Good night", "تصبح على خير"),
        RawTerm("What", "ماذا"),
        RawTerm("Why", "لماذا"),
        RawTerm("Who", "من"),
        RawTerm("Where", "أين"),
        RawTerm("When", "متى"),
        RawTerm("How", "كيف"),
        RawTerm("Really", "حقاً"),
        RawTerm("Wait a moment", "انتظر لحظة"),
        RawTerm("Just a second", "لحظة واحدة"),
        RawTerm("Next", "التالي"),
        RawTerm("Previous", "السابق"),
        RawTerm("Start", "ابدأ"),
        RawTerm("Begin", "ابدأ"),
        RawTerm("Pause", "إيقاف مؤقت"),
        RawTerm("Resume", "استئناف"),
        RawTerm("Retry", "إعادة المحاولة"),
        RawTerm("Done", "تم"),
        RawTerm("Finish", "إنهاء"),
        RawTerm("Continue?", "متابعة؟")
    )
}
