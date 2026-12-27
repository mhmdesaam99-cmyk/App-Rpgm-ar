package com.example.engine

import com.example.data.GlossaryEntry
import com.example.data.GlossaryGender

/**
 * Curated offline RPG Maker MV/MZ terminology and UI dictionary (~210 entries).
 * Used as an instant zero-download baseline in the independent local translator.
 * User-imported `.txt` glossary entries always take higher priority and override built-in terms.
 */
object BuiltInRpgGlossary {

    val entries: List<GlossaryEntry> by lazy {
        RAW_TERMS.map { (source, arabic, gender) ->
            GlossaryEntry(
                key = source,
                originalName = source,
                arabicName = arabic,
                gender = gender,
                hasAl = arabic.trim().startsWith("ال")
            )
        }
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
     * Looks up a whole line (ignoring leading/trailing whitespace and simple outer punctuation)
     * in the merged glossary. Useful for instant zero-latency translation of UI commands,
     * battle labels, items, and exact user `.txt` entries.
     */
    fun translateExactPhrase(
        input: String,
        mergedGlossary: List<GlossaryEntry>
    ): String? {
        if (input.isBlank() || mergedGlossary.isEmpty()) return null
        val leadingWs = input.takeWhile { it.isWhitespace() }
        val trailingWs = input.takeLastWhile { it.isWhitespace() }
        val core = input.trim()
        if (core.isEmpty() || core.startsWith("\\")) return null

        val lookup = HashMap<String, String>(mergedGlossary.size)
        for (entry in mergedGlossary) {
            val k = entry.originalName.ifBlank { entry.key }.trim()
            val v = entry.arabicName.trim()
            if (k.isNotEmpty() && v.isNotEmpty() && !k.startsWith("\\")) {
                lookup.putIfAbsent(k.lowercase(), v)
            }
        }

        // Exact core match
        lookup[core.lowercase()]?.let { return "$leadingWs$it$trailingWs" }

        // Core match stripping simple trailing punctuation (., !, ?, :, ...)
        val strippedTrailing = core.trimEnd('.', '!', '?', ':', '…')
        if (strippedTrailing.isNotEmpty() && strippedTrailing.length < core.length) {
            val suffix = core.substring(strippedTrailing.length)
            val localizedSuffix = suffix
                .replace("?", "؟")
                .replace(";", "؛")
                .replace(",", "،")
            lookup[strippedTrailing.lowercase()]?.let {
                return "$leadingWs$it$localizedSuffix$trailingWs"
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
        RawTerm("Continue", "متابعة"),
        RawTerm("Options", "الإعدادات"),
        RawTerm("Settings", "الإعدادات"),
        RawTerm("Load Game", "تحميل لعبة"),
        RawTerm("Save Game", "حفظ اللعبة"),
        RawTerm("Title Screen", "شاشة العنوان"),
        RawTerm("To Title", "إلى العنوان"),
        RawTerm("Game End", "إنهاء اللعبة"),
        RawTerm("Shutdown", "إغلاق"),
        RawTerm("Quit", "خروج"),
        RawTerm("Exit", "خروج"),
        RawTerm("Save", "حفظ"),
        RawTerm("Load", "تحميل"),
        RawTerm("Cancel", "إلغاء"),
        RawTerm("Back", "رجوع"),
        RawTerm("Close", "إغلاق"),
        RawTerm("Confirm", "تأكيد"),
        RawTerm("OK", "حسناً"),
        RawTerm("Yes", "نعم"),
        RawTerm("No", "لا"),
        RawTerm("On", "تشغيل"),
        RawTerm("Off", "إيقاف"),
        RawTerm("File", "ملف"),
        RawTerm("Always Dash", "الجري الدائم"),
        RawTerm("Command Remember", "تذكر الأمر"),
        RawTerm("Touch UI", "واجهة اللمس"),
        RawTerm("BGM Volume", "مستوى الموسيقى"),
        RawTerm("BGS Volume", "مستوى أصوات الخلفية"),
        RawTerm("ME Volume", "مستوى المقاطع الموسيقية"),
        RawTerm("SE Volume", "مستوى المؤثرات الصوتية"),
        RawTerm("Volume", "مستوى الصوت"),
        RawTerm("Language", "اللغة"),
        RawTerm("Difficulty", "الصعوبة"),
        RawTerm("Easy", "سهل"),
        RawTerm("Normal", "عادي"),
        RawTerm("Hard", "صعب"),
        RawTerm("Controls", "التحكم"),
        RawTerm("Credits", "الشكر والتقدير"),
        RawTerm("Play Time", "وقت اللعب"),
        RawTerm("Location", "الموقع"),
        RawTerm("Gold", "الذهب"),
        RawTerm("Money", "المال"),
        RawTerm("Victory", "انتصار"),
        RawTerm("Defeat", "هزيمة"),
        RawTerm("Game Over", "انتهت اللعبة"),
        RawTerm("Level Up", "ارتقاء المستوى"),
        RawTerm("Obtained", "تم الحصول على"),
        RawTerm("Found", "تم العثور على"),

        // In-Game Menu Categories
        RawTerm("Item", "أداة"),
        RawTerm("Items", "الأدوات"),
        RawTerm("Key Item", "أداة مهمة"),
        RawTerm("Key Items", "الأدوات المهمة"),
        RawTerm("Skill", "مهارة"),
        RawTerm("Skills", "المهارات"),
        RawTerm("Magic", "سحر"),
        RawTerm("Equip", "تجهيز"),
        RawTerm("Equipment", "المعدات"),
        RawTerm("Status", "الحالة"),
        RawTerm("Formation", "التشكيل"),
        RawTerm("Party", "الفريق"),
        RawTerm("Inventory", "الحقيبة"),
        RawTerm("Quest", "مهمة"),
        RawTerm("Quests", "المهام"),
        RawTerm("Quest Log", "سجل المهام"),
        RawTerm("Journal", "اليوميات"),
        RawTerm("Map", "الخريطة"),
        RawTerm("World Map", "خريطة العالم"),
        RawTerm("Fast Travel", "سفر سريع"),
        RawTerm("Craft", "صناعة"),
        RawTerm("Crafting", "الصناعة"),
        RawTerm("Optimize", "تحسين تلقائي"),
        RawTerm("Clear", "إزالة"),
        RawTerm("Remove", "إزالة"),
        RawTerm("Unequip", "نزع التجهيز"),
        RawTerm("Use", "استخدام"),
        RawTerm("Equip All", "تجهيز الكل"),

        // Battle Commands & Mechanics
        RawTerm("Fight", "قتال"),
        RawTerm("Battle", "معركة"),
        RawTerm("Attack", "هجوم"),
        RawTerm("Guard", "دفاع"),
        RawTerm("Defend", "دفاع"),
        RawTerm("Escape", "هروب"),
        RawTerm("Run", "هروب"),
        RawTerm("Flee", "فرار"),
        RawTerm("Wait", "انتظار"),
        RawTerm("Skip", "تخطي"),
        RawTerm("Auto Battle", "قتال تلقائي"),
        RawTerm("Critical", "ضربة حرجة"),
        RawTerm("Critical Hit", "ضربة حرجة"),
        RawTerm("Miss", "أخطأ"),
        RawTerm("Evade", "تفادي"),
        RawTerm("Dodge", "تفادي"),
        RawTerm("Counter", "هجوم مضاد"),
        RawTerm("Reflect", "انعكاس"),
        RawTerm("Absorb", "امتصاص"),
        RawTerm("Damage", "ضرر"),
        RawTerm("Heal", "شفاء"),
        RawTerm("Recover", "استعادة"),
        RawTerm("Revive", "إنعاش"),
        RawTerm("Summon", "استدعاء"),
        RawTerm("Target", "الهدف"),
        RawTerm("All Enemies", "جميع الأعداء"),
        RawTerm("All Allies", "جميع الحلفاء"),
        RawTerm("Ally", "حليف"),
        RawTerm("Allies", "الحلفاء"),
        RawTerm("Enemy", "عدو"),
        RawTerm("Enemies", "الأعداء"),
        RawTerm("Turn", "دور"),

        // Stats & Attributes
        RawTerm("Level", "المستوى"),
        RawTerm("EXP", "الخبرة"),
        RawTerm("Experience", "الخبرة"),
        RawTerm("Next Level", "المستوى التالي"),
        RawTerm("Max HP", "أقصى صحة"),
        RawTerm("Max MP", "أقصى سحر"),
        RawTerm("HP", "الصحة"),
        RawTerm("MP", "السحر"),
        RawTerm("TP", "الطاقة"),
        RawTerm("STR", "القوة"),
        RawTerm("Strength", "القوة"),
        RawTerm("ATK", "الهجوم"),
        RawTerm("DEF", "الدفاع"),
        RawTerm("MAT", "الهجوم السحري"),
        RawTerm("MDF", "الدفاع السحري"),
        RawTerm("AGI", "الرشاقة"),
        RawTerm("Agility", "الرشاقة"),
        RawTerm("LUK", "الحظ"),
        RawTerm("Luck", "الحظ"),
        RawTerm("Speed", "السرعة"),
        RawTerm("Evasion", "التفادي"),
        RawTerm("Accuracy", "الدقة"),
        RawTerm("Power", "القوة"),

        // Equipment Slots & Gear
        RawTerm("Weapon", "سلاح"),
        RawTerm("Weapons", "الأسلحة"),
        RawTerm("Armor", "درع"),
        RawTerm("Armors", "الدروع"),
        RawTerm("Shield", "ترس"),
        RawTerm("Helm", "خوذة"),
        RawTerm("Helmet", "خوذة"),
        RawTerm("Body", "الجسد"),
        RawTerm("Accessory", "ملحق"),
        RawTerm("Accessories", "الملحقات"),
        RawTerm("Sword", "سيف"),
        RawTerm("Fire Sword", "سيف النار"),
        RawTerm("Ice Sword", "سيف الجليد"),
        RawTerm("Iron Sword", "سيف حديدي"),
        RawTerm("Dagger", "خنجر"),
        RawTerm("Axe", "فأس"),
        RawTerm("Spear", "رمح"),
        RawTerm("Bow", "قوس"),
        RawTerm("Arrow", "سهم"),
        RawTerm("Staff", "عصا سحرية"),
        RawTerm("Wand", "صولجان"),
        RawTerm("Ring", "خاتم"),
        RawTerm("Amulet", "تميمة"),
        RawTerm("Boots", "حذاء"),
        RawTerm("Gloves", "قفازات"),
        RawTerm("Cloak", "عباءة"),
        RawTerm("Robe", "رداء"),
        RawTerm("Leather Armor", "درع جلدي"),
        RawTerm("Iron Armor", "درع حديدي"),
        RawTerm("Key", "مفتاح"),
        RawTerm("Lockpick", "أداة فتح أقفال"),
        RawTerm("Torch", "مشعل"),
        RawTerm("Lantern", "فانوس"),
        RawTerm("Rope", "حبل"),

        // Consumables & Loot
        RawTerm("Potion", "جرعة"),
        RawTerm("Healing Potion", "جرعة شفاء"),
        RawTerm("Hi-Potion", "جرعة متقدمة"),
        RawTerm("Magic Water", "ماء سحري"),
        RawTerm("Mana Potion", "جرعة سحر"),
        RawTerm("Elixir", "إكسير"),
        RawTerm("Antidote", "ترياق"),
        RawTerm("Herb", "عشبة"),
        RawTerm("Bandage", "ضمادة"),
        RawTerm("Food", "طعام"),
        RawTerm("Bread", "خبز"),
        RawTerm("Water", "ماء"),
        RawTerm("Treasure", "كنز"),
        RawTerm("Chest", "صندوق"),
        RawTerm("Treasure Chest", "صندوق كنز"),
        RawTerm("Gem", "جوهرة"),
        RawTerm("Crystal", "بلورة"),
        RawTerm("Coin", "عملة"),
        RawTerm("Coins", "عملات"),

        // Status Effects
        RawTerm("Poison", "سم"),
        RawTerm("Poisoned", "مسموم"),
        RawTerm("Blind", "عمى"),
        RawTerm("Silence", "صمت"),
        RawTerm("Sleep", "نوم"),
        RawTerm("Asleep", "نائم"),
        RawTerm("Paralyze", "شلل"),
        RawTerm("Paralyzed", "مشلول"),
        RawTerm("Stun", "إذهال"),
        RawTerm("Stunned", "مذهول"),
        RawTerm("Confuse", "ارتباك"),
        RawTerm("Confused", "مرتبك"),
        RawTerm("Burn", "حرق"),
        RawTerm("Freeze", "تجميد"),
        RawTerm("Frozen", "متجمد"),
        RawTerm("Curse", "لعنة"),
        RawTerm("Cursed", "ملعون"),
        RawTerm("Weak", "ضعيف"),
        RawTerm("Knocked Out", "مغمى عليه"),
        RawTerm("Dead", "ميت"),
        RawTerm("Alive", "حي"),
        RawTerm("Healthy", "سليم"),

        // Elements
        RawTerm("Fire", "نار"),
        RawTerm("Ice", "جليد"),
        RawTerm("Water", "ماء"),
        RawTerm("Thunder", "رعد"),
        RawTerm("Lightning", "برق"),
        RawTerm("Earth", "أرض"),
        RawTerm("Wind", "رياح"),
        RawTerm("Light", "نور"),
        RawTerm("Holy", "مقدس"),
        RawTerm("Dark", "ظلام"),
        RawTerm("Darkness", "ظلام"),
        RawTerm("Physical", "جسدي"),

        // Shops & Economy
        RawTerm("Shop", "متجر"),
        RawTerm("Buy", "شراء"),
        RawTerm("Sell", "بيع"),
        RawTerm("Possession", "في الحوزة"),
        RawTerm("Owned", "مملوك"),
        RawTerm("Price", "السعر"),
        RawTerm("Total", "المجموع"),
        RawTerm("Free", "مجاني"),
        RawTerm("Sold Out", "نفدت الكمية"),
        RawTerm("Inn", "نُزل"),
        RawTerm("Tavern", "حانة"),
        RawTerm("Rest", "استراحة"),

        // Roles, NPCs & Locations
        RawTerm("Hero", "البطل", GlossaryGender.MALE),
        RawTerm("Knight", "فارس", GlossaryGender.MALE),
        RawTerm("Warrior", "محارب", GlossaryGender.MALE),
        RawTerm("Mage", "ساحر", GlossaryGender.MALE),
        RawTerm("Wizard", "ساحر", GlossaryGender.MALE),
        RawTerm("Healer", "معالج", GlossaryGender.MALE),
        RawTerm("Cleric", "رجل دين", GlossaryGender.MALE),
        RawTerm("Archer", "رامي", GlossaryGender.MALE),
        RawTerm("Thief", "لص", GlossaryGender.MALE),
        RawTerm("Rogue", "محتال", GlossaryGender.MALE),
        RawTerm("Mercenary", "مرتزق", GlossaryGender.MALE),
        RawTerm("Soldier", "جندي", GlossaryGender.MALE),
        RawTerm("Captain", "قائد", GlossaryGender.MALE),
        RawTerm("Guard", "حارس", GlossaryGender.MALE),
        RawTerm("King", "ملك", GlossaryGender.MALE),
        RawTerm("Queen", "ملكة", GlossaryGender.FEMALE),
        RawTerm("Prince", "أمير", GlossaryGender.MALE),
        RawTerm("Princess", "أميرة", GlossaryGender.FEMALE),
        RawTerm("Mayor", "العمدة", GlossaryGender.MALE),
        RawTerm("Villager", "قروي", GlossaryGender.MALE),
        RawTerm("Merchant", "تاجر", GlossaryGender.MALE),
        RawTerm("Shopkeeper", "صاحب المتجر", GlossaryGender.MALE),
        RawTerm("Blacksmith", "حداد", GlossaryGender.MALE),
        RawTerm("Innkeeper", "صاحب النُزل", GlossaryGender.MALE),
        RawTerm("Dragon", "تنين", GlossaryGender.UNKNOWN),
        RawTerm("Monster", "وحش", GlossaryGender.UNKNOWN),
        RawTerm("Slime", "سلايم", GlossaryGender.UNKNOWN),
        RawTerm("Goblin", "غوبلن", GlossaryGender.UNKNOWN),
        RawTerm("Skeleton", "هيكل عظمي", GlossaryGender.UNKNOWN),
        RawTerm("Ghost", "شبح", GlossaryGender.UNKNOWN),
        RawTerm("Wolf", "ذئب", GlossaryGender.UNKNOWN),
        RawTerm("Village", "قرية"),
        RawTerm("Town", "بلدة"),
        RawTerm("City", "مدينة"),
        RawTerm("Capital", "العاصمة"),
        RawTerm("Castle", "قلعة"),
        RawTerm("Forest", "غابة"),
        RawTerm("Cave", "كهف"),
        RawTerm("Dungeon", "سرداب"),
        RawTerm("Mountain", "جبل"),
        RawTerm("River", "نهر"),
        RawTerm("Harbor", "ميناء"),
        RawTerm("Port", "ميناء"),
        RawTerm("Temple", "معبد"),
        RawTerm("Church", "كنيسة"),
        RawTerm("Library", "مكتبة"),
        RawTerm("Guild", "النقابة"),
        RawTerm("House", "منزل"),
        RawTerm("Room", "غرفة"),
        RawTerm("Door", "باب"),
        RawTerm("Gate", "بوابة"),
        RawTerm("Bridge", "جسر"),

        // Common Short Dialogue Replies & Interactions
        RawTerm("Hello", "مرحباً"),
        RawTerm("Hi", "أهلاً"),
        RawTerm("Hey", "مهلاً"),
        RawTerm("Welcome", "أهلاً وسهلاً"),
        RawTerm("Goodbye", "وداعاً"),
        RawTerm("Bye", "وداعاً"),
        RawTerm("See you later", "أراك لاحقاً"),
        RawTerm("Thank you", "شكراً لك"),
        RawTerm("Thanks", "شكراً"),
        RawTerm("Please", "من فضلك"),
        RawTerm("Sorry", "آسف"),
        RawTerm("Excuse me", "معذرة"),
        RawTerm("Wait", "انتظر"),
        RawTerm("Stop", "توقف"),
        RawTerm("Leave", "مغادرة"),
        RawTerm("Stay", "البقاء"),
        RawTerm("Go", "انطلق"),
        RawTerm("Come here", "تعال إلى هنا"),
        RawTerm("Help", "مساعدة"),
        RawTerm("Talk", "تحدث"),
        RawTerm("Open", "فتح"),
        RawTerm("Locked", "مقفل"),
        RawTerm("Empty", "فارغ"),
        RawTerm("Nothing", "لا شيء"),
        RawTerm("Unknown", "غير معروف"),
        RawTerm("Warning", "تحذير"),
        RawTerm("Error", "خطأ"),
        RawTerm("Success", "نجاح"),
        RawTerm("Failed", "فشل"),
        RawTerm("Completed", "مكتمل"),
        RawTerm("Complete", "اكتمل"),
        RawTerm("Locked Door", "باب مقفل"),
        RawTerm("Of course", "بالطبع"),
        RawTerm("Maybe", "ربما"),
        RawTerm("Never mind", "لا بأس"),
        RawTerm("Good luck", "حظاً موفقاً"),
        RawTerm("Be careful", "كن حذراً"),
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
        RawTerm("Next", "التالي"),
        RawTerm("Previous", "السابق"),
        RawTerm("Start", "ابدأ"),
        RawTerm("Pause", "إيقاف مؤقت"),
        RawTerm("Resume", "استئناف"),
        RawTerm("Retry", "إعادة المحاولة"),
        RawTerm("Done", "تم")
    )
}
