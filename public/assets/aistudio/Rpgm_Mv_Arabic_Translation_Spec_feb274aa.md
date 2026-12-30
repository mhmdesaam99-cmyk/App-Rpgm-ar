# الدليل الهندسي الكامل لترجمة ألعاب RPG Maker MV إلى العربية (مواصفات تحديث التطبيق في Google AI Studio Build)

هذا المستند مبني على فحص برمجي شامل لجميع ملفات `data.zip` (**161 ملف JSON**) للعبة *A Struggle With Sin 0.6.3.5* (محرك RPG Maker MV)، ومصمّم ليكون مرجعاً مباشراً يُسلَّم إلى **Google AI Studio Build** لإعادة بناء محرك الاستخراج، والترجمة، والتعرّف على الجنس (المذكر/المؤنث)، وحماية الرموز، وتفعيل **الفلاتر الداخلية المخفية** بدلاً من الفلاتر الظاهرة المعطّلة.

---

## 1. المبادئ الأساسية الثابتة

- **صيغة العربية**: أخرج النص العربي **طبيعياً ومقروءاً** (Unicode عادي)، ويُمنع منعاً باتاً عكس الحروف أو تشكيلها مسبقاً بنطاق Presentation Forms-B (`\uFE70-\uFEFF`) لأن إضافة `ArabicFix.js` على Android (MaldiVes Player) تتولى الربط والعكس وقت التشغيل.
- **سلامة ملفات JSON**: حافظ على جميع المفاتيح (`keys`)، والمعرّفات (`id`)، وترتيب المصفوفات، وعدد الأحداث (`events`) والأوامر (`list`) دون أي حذف أو تغيير هيكلي.
- **حالة الأحرف في Android**: نظام Android حساس لحالة الأحرف (Case-Sensitive)، لذا يجب مطابقة أسماء الملفات وملفات الإضافات حرفياً.
- **إزالة الفلاتر المعطّلة**: تُزال جميع أزرار/خيارات الفلاتر اليدوية غير الفعّالة من واجهة المستخدم (UI)، وتُستبدل بـ **فلاتر داخلية تلقائية ومخفية** تعمل بصمت في الطبقة الخلفية (Pre-Filter + Masker + Post-Validator).

---

## 2. تصنيف ملفات `data.zip` (161 ملفاً)

| الفئة | العدد | أسماء الملفات | الإجراء المطلوب |
| :--- | :---: | :--- | :--- |
| الخرائط | 140 | `Map001.json` إلى `Map140.json` | استخراج نصوص الأحداث + `displayName` فقط |
| الأحداث المشتركة | 1 | `CommonEvents.json` | استخراج نصوص الأحداث (تجاهل `name` لأنه عنوان للمطور) |
| قاعدة البيانات والنظام | 11 | `Actors.json`, `Armors.json`, `Classes.json`, `Enemies.json`, `Items.json`, `MapInfos.json`, `Skills.json`, `States.json`, `System.json`, `Troops.json`, `Weapons.json` | استخراج الحقول النصية المحددة فقط وحماية `note` |
| ملفات المحرك والرسوم | 9 | `Animations.json`, `BattleHUD.json`, `DataEX.json`, `Doodads.json`, `MapHUD.json`, `Notes.json`, `Tilesets.json`, `Windows.json`, `package.json` | **تجاهل كلي (نسخ كما هي بدون أي تعديل)** |

---

## 3. الطريقة الصحيحة لاستخراج النصوص

### 3.1 أكواد الأوامر داخل الخرائط و `CommonEvents.json` و `Troops.json`

بناءً على الإحصاء الفعلي من جميع الـ 161 ملفاً:

| كود الأمر | التكرار الفعلي | الوظيفة | قاعدة الاستخراج |
| :---: | :---: | :--- | :--- |
| `101` | 85,098 | تهيئة مربع الحوار (وجه + موضع) | **لا يُترجم** — يُقرأ فقط لاستخراج `faceName` (`parameters[0]`) لتحديد المتحدث والجنس. (في MV طول المصفوفة دائماً **4 عناصر** ولا يوجد `parameters[4]` للاسم) |
| `401` | 140,100 | سطر نص حوار | **يُستخرج ويُترجم** — **يجب دمج أسطر `401` المتتالية** التابعة لنفس الأمر `101` في فقرة واحدة قبل الترجمة ثم إعادة تقسيمها |
| `405` | نادر | سطر نص تمرير (Scrolling Text) | **يُستخرج ويُترجم** (بنفس منطق دمج الأسطر المتتالية) |
| `102` | 2,569 | قائمة اختيارات اللاعب | **يُستخرج ويُترجم** كل عنصر داخل مصفوفة `parameters[0]` (مع الحفاظ على عدد العناصر حرفياً) |
| `402` | 7,195 | فرع شرط اختيار | **يُزامَن مع `102`** — يجب أن يطابق نص `parameters[1]` النص المترجم المقابل في `102` حرفياً |
| `320` | قليل | تغيير اسم شخصية | ترجمة `parameters[1]` فقط إذا كان نصاً ظاهراً للاعب |
| `324` | قليل | تغيير لقب شخصية | ترجمة `parameters[1]` فقط |
| `325` | قليل | تغيير ملف تعريف شخصية | ترجمة `parameters[1]` فقط |
| `356` | 18,196 | أمر إضافة (Plugin Command) | **لا يُترجم كله** — يُفحص البادئة؛ تُستخرج فقط الأجزاء النصية الظاهرة للاعب (انظر القسم 6) |
| `355` / `655` | 16,072 / 67,716 | سكربت JavaScript | **تجاهل داخلي افتراضي** (لا يُرسل للمترجم أبداً إلا عند استخراج نصوص آمنة داخل دوال عرض معروفة) |
| `108` / `408` | 11,421 / 2,913 | تعليقات المطور (`Comment`) | **تجاهل كلي** — تحتوي على وسوم إضاءة وملاحظات برمجية مثل `<light>` |

### 3.2 القاعدة الذهبية لدمج أسطر `401`

توزيع عدد أسطر `401` لكل رسالة `101` في هذه اللعبة:
- سطر واحد: **35,048** رسالة
- سطران: **45,394** رسالة
- 3 أسطر: **4,360** رسالة
- 4 أسطر: **296** رسالة

أكثر من **58% من الحوارات مقسمة على سطرين إلى 4 أسطر**. الترجمة السطرية المنفصلة تدمر القواعد العربية وتفصل الفاعل عن الفعل. الحل الصحيح:
1. اجمع كل أسطر `401` المتتالية بعد أمر `101` في نص واحد بفاصل سطر مؤقت أو مسافة ذكية.
2. افصل وسم المتحدث في بداية السطر الأول (مثل `\n<\n[1]>`) واحفظه خارج نص الترجمة، ثم أعد لصقه في بداية الناتج بعد الترجمة.
3. أرسل الجملة الكاملة للترجمة مع تمرير سياق المتحدث (`speakerName`, `gender`).
4. أعد تقسيم النص المترجم إلى **نفس عدد أسطر `401` الأصلية** (عند أقرب مسافة أو علامة ترقيم)، أو ضع النص الكامل في سطر مناسب إذا كان القالب يدعم التفاف الأسطر، دون ترك أسطر `401` مفقودة إذا كانت الأداة تتوقع نفس الطول.

### 3.3 الحقول المستخرجة من ملفات قاعدة البيانات (11 ملفاً)

| الملف | الحقول التي تُترجم | الحقول التي يُمنع ترجمتها |
| :--- | :--- | :--- |
| `Actors.json` | `name`, `nickname`, `profile` (مع مراعاة قواعد الأسماء) | `faceName`, `characterName`, `battlerName`, `note` (ما عدا وسوم العرض إن وجدت) |
| `Classes.json` | `name`, `<Help Description>` إن وجد | `note` البرمجي |
| `Skills.json` | `name`, `description`, `message1`, `message2`, `<Help Description>` | `note`، معادلات الضرر (`damage.formula`) |
| `Items.json` | `name`, `description`, `<Help Description>` | `note`, `<Synthesis Ingredients>`, `CraftCategoryText` |
| `Weapons.json` / `Armors.json` | `name`, `description`, `<Help Description>` | `note`, `<Weapon Image>`, `<Equip Set>` |
| `Enemies.json` | `name` | `battlerName`, `note` |
| `States.json` | `name`, `message1`, `message2`, `message3`, `message4` | `note` |
| `Troops.json` | أوامر الأحداث داخل `pages[].list` فقط | `name` الخاص بـ Troop |
| `MapInfos.json` | `name` (اسم الخريطة الظاهر إن لزم) | `parentId`, `order` |
| `System.json` | `gameTitle`, `currencyUnit`, `elements`, `skillTypes`, `weaponTypes`, `armorTypes`, `equipTypes`, `terms.basic`, `terms.commands`, `terms.params`, `terms.messages` | `switches`, `variables`, `airship`, `boat`, `ship`, `sounds` |

**تنبيه برمجي مهم لملفات العناصر والتصنيع (`Items/Weapons/Armors/plugins.js`):**
- أبقِ `CraftCategoryText` غير مترجم (`'Craft'`).
- لا تترجم أسماء المكونات داخل `<Synthesis Ingredients>`؛ وعند الحاجة حوّلها إلى `item <ID>: <qty>`.
- حوّل شروط `user.name() === '...'` داخل `note` إلى `user.actorId() === <ID>` حتى لا تنكسر عند ترجمة أسماء الشخصيات.

---

## 4. طريقة التعرف على المذكر والمؤنث (Gender & Speaker Detection)

في RPG Maker MV لا يوجد حقل جنس صريح في الحوار، لذا يجب أن يبني التطبيق **محرك استنتاج متسلسل بالأولوية** قبل إرسال كل كتلة `101 + 401` إلى نموذج الترجمة:

### 4.1 تسلسل الأولوية (من الأقوى للأضعف)

1. **وسم المتحدث في بداية أول سطر `401`** (إن وجد):
   - `\n<\n[ID]>`, `\nd<\n[ID]>`, `\nt<\n[ID]>` → استخرج `ID` وابحث عنه في `GENDER_BY_ACTOR_ID`.
   - `\n<Literal Name>` → طبّع الاسم وابحث عنه في `GENDER_BY_NAME`.
2. **اسم ملف الوجه (`faceName`) في أمر `101` (`parameters[0]`)**:
   - في هذه اللعبة توجد أرقام قبل أو بعد الاسم للدلالة على التعبير أو الملابس أو المعرف، مثل: `4Jack1`, `2Jack1`, `3Athia81`, `3Bianca27`, `Tia16`.
   - استخدم التعبير النمطي للتطبيع:
     ```ts
     function normalizeFaceName(rawFace: string): string {
       if (!rawFace) return "";
       return rawFace
         .trim()
         .replace(/^\d+/, "")   // إزالة أرقام البادئة مثل 4Jack1 -> Jack1
         .replace(/\d+$/, "")   // إزالة أرقام اللاحقة مثل Jack1 -> Jack
         .toLowerCase();
     }
     ```
3. **قاعدة `Actors.json` والأسماء المستعارة**:
   - بعض الشخصيات تشترك في نفس `faceName` (مثل ID `40` = `guardian` → `Marcus2`، ID `41` = `protege` و ID `51` = `Friend` و ID `153` = `Hunt` → `Jack1`، ID `42` = `friend` → `Mira3`).
4. **السياق السابق (`lastSpeakerGender`)**:
   - إذا كان `faceName` فارغاً ولا يوجد وسم `\n<...>`، افترض أنه **راوٍ / وصف / حوار داخلي لبطل اللعبة (مذكر)** ما لم يتضمن النص ضمائر صريحة (`she/her`).
5. **المخاطَب (`listenerGender`)**:
   - احتفظ بآخر شخصية مختلفة تحدثت في نفس الحدث (ضمن نافذة آخر 3 أوامر `101`). إذا تحدث `Jack` (مذكر) بعد `Tia` (مؤنث)، فغالباً يكون الخطاب موجهاً لـ **مؤنث** (`أنتِ` / `لچ` / `تعالي`).

### 4.2 قاموس الشخصيات الرئيسي (مستخرج من `Actors.json` و `faceName`)

> ملاحظة: هذا القاموس يغطي الأسماء الأساسية في `data.zip` لتوجيه الترجمة العربية فقط، ويمكن توسيعه تلقائياً من داخل التطبيق لأي لعبة أخرى عبر تحليل `Actors.json` والأسماء/الوجوه.

```json
{
  "genderByActorId": {
    "1": "male", "2": "male", "3": "female", "4": "female", "5": "male",
    "7": "female", "8": "male", "9": "female", "10": "male", "11": "male",
    "12": "female", "13": "female", "14": "female", "15": "female", "16": "female",
    "17": "male", "18": "female", "19": "female", "20": "female", "21": "female",
    "22": "male", "25": "female", "27": "female", "28": "female", "29": "female",
    "30": "male", "31": "male", "32": "female", "33": "male", "34": "female",
    "35": "female", "36": "female", "37": "male", "39": "female",
    "40": "male", "41": "male", "42": "female", "49": "female", "50": "male",
    "51": "male", "53": "male", "54": "female", "55": "female", "56": "female",
    "57": "male", "61": "female", "63": "male", "65": "male", "66": "female",
    "67": "female", "68": "female", "69": "female", "70": "female", "73": "female",
    "74": "male", "81": "female", "82": "male", "88": "female", "89": "female",
    "106": "male", "107": "male", "108": "male", "110": "male", "114": "female",
    "115": "female", "121": "female", "127": "female", "130": "male", "153": "male"
  },
  "genderByFaceKey": {
    "jack": "male", "marcus": "male", "thomas": "male", "dave": "male",
    "giron": "male", "rick": "male", "lucius": "male", "john": "male",
    "dazan": "male", "dasan": "male", "eric": "male", "francis": "male",
    "roderic": "male", "karl": "male", "ulf": "male", "bjorn": "male",
    "mira": "female", "frisha": "female", "emily": "female", "kate": "female",
    "claire": "female", "lyvia": "female", "arianna": "female", "witch": "female",
    "tia": "female", "katherin": "female", "penny": "female", "anya": "female",
    "verena": "female", "bianca": "female", "shanna": "female", "raaisha": "female",
    "yasmine": "female", "julia": "female", "natasha": "female", "hiba": "female",
    "ophilia": "female", "sabrina": "female", "melissa": "female", "elynea": "female",
    "liandra": "female", "athia": "female", "sophie": "female", "helena": "female",
    "carmen": "female", "elisabeth": "female", "lilly": "female", "tessa": "female"
  }
}
```

### 4.3 قواعد التصريف العربي عند الترجمة

| الحالة | القاعدة |
| :--- | :--- |
| المتحدث **مذكر** والمخاطَب **مؤنث** | المتكلم: مذكر (`آني رايح / أنا متأكد`) — المخاطَب: مؤنث (`أنتِ / شنو تريدين؟ / إجا وقتچ`) |
| المتحدث **مؤنث** والمخاطَب **مذكر** | المتكلم: مؤنث (`آني رايحة / أنا متأكدة`) — المخاطَب: مذكر (`أنتَ / شنو تريد؟ / إجا وقتك`) |
| المتحدث **غير معروف / راوٍ** | استخدم صيغة محايدة أو مذكر افتراضي موجّه للبطل (`Player` = `Jack`) |
| اختيارات اللاعب (`code 102`) | دائماً بصوت اللاعب **المذكر** (`أسألها`, `أوافق`, `أروح وياها`) ما لم يثبت أن المشهد من منظور شخصية أنثى |

---

## 5. سجل جميع الرموز والأكواد (مستخرج فعلياً من الـ 161 ملفاً)

### 5.1 تحذير حرج جداً: التداخل (Nesting)

في هذه اللعبة، وسوم اسم المتحدث **متداخلة** بهذا الشكل:
- `\n<\n[1]>` (الأكثر شيوعاً — **19,136 مرة**)
- `\nd<\n[16]>` (**1,951 مرة**)
- `\nt<\n[16]>` (**90 مرة**)

إذا طبّقت استبدال `\n[1]` **قبل** `\n<...>`, سيتدمر الوسم وتضيع الأقواس. **يجب دائماً إخفاء وسوم `<>` أولاً، ثم `[]`، ثم الرموز المفردة، ثم `%`.**

### 5.2 جدول جميع الرموز المكتشفة وتكرارها الفعلي

| النوع | الرمز | التكرار | الوظيفة |
| :--- | :--- | :---: | :--- |
| **أقواس زاوية** | `\n<...>` | 49,920 | صندوق اسم المتحدث (يمين/وسط) |
| **أقواس زاوية** | `\nd<...>` | 28,825 | صندوق اسم المتحدث (إضافة ثانية) |
| **أقواس زاوية** | `\nt<...>` | 226 | صندوق اسم المتحدث (علوي) |
| **أقواس مربعة** | `\n[ID]` / `\N[ID]` | 99,550 / 163 | اسم الشخصية بالمعرّف |
| **أقواس مربعة** | `\c[ID]` / `\C[ID]` | 7,083 / 392 | تغيير لون النص |
| **أقواس مربعة** | `\i[ID]` / `\I[ID]` | 2,637 / 28 | رسم أيقونة |
| **أقواس مربعة** | `\ii[ID]` | 703 | اسم وأيقونة عنصر (Item) |
| **أقواس مربعة** | `\m[ID]` | 471 | رمز حركة/تعبير مخصص (`\m[1]`, `\m[2]`) |
| **أقواس مربعة** | `\v[ID]` | 298 | قيمة متغير رقمي أو نصي |
| **أقواس مربعة** | `\iw[ID]` | 8 | اسم/أيقونة سلاح |
| **أقواس مربعة** | `\is[ID]` | 5 | اسم/أيقونة مهارة |
| **أقواس مربعة** | `\BST[id,face]` | 3 | تبديل صورة Bust داخل النص |
| **أقواس مربعة** | `\nt[ID]` | 2 | وسم اسم مخصص |
| **أقواس مربعة** | `\ia[ID]` | 1 | اسم/أيقونة درع |
| **أقواس مربعة** | `\nf[ID]` | 1 | وسم مخصص |
| **رموز مفردة** | `\.` | 144 | توقف ربع ثانية |
| **رموز مفردة** | `\{` / `\}` | 121 / 65 | تكبير / تصغير الخط |
| **رموز مفردة** | `\|` | 104 | توقف ثانية كاملة |
| **رموز مفردة** | `\c` | 79 | إعادة تعيين اللون |
| **رموز مفردة** | `\n` | 70 | سطر جديد أو تسلسل حرفي |
| **رموز مفردة** | `\v`, `\!`, `\G` | 1 لكل منها | متغير / انتظار زر / عملة |
| **متغيرات `%`** | `%1`, `%2`, `%3`, `%b` | 76 / 17 / 9 / 1 | وسائط رسائل القتال والحالات |

### 5.3 كود الإخفاء والاسترجاع (Masking / Unmasking) بالترتيب الصحيح

```ts
// الترتيب إلزامي: وسوم <> أولاً (لأنها تحتوي على \n[ID] بداخلها)
const CONTROL_CODE_REGEX =
  /\\[A-Za-z_]+<[^>]*>|\\[A-Za-z_]+\[[^\]]*\]|\\fi|\\fr|\\[A-Za-z.!|{}^$><]|%[0-9a-zA-Z]/g;

export interface MaskResult {
  masked: string;
  tokens: string[];
}

export function maskControlCodes(text: string): MaskResult {
  const tokens: string[] = [];
  const masked = text.replace(CONTROL_CODE_REGEX, (match) => {
    const idx = tokens.length;
    tokens.push(match);
    return `[[C${idx}]]`;
  });
  return { masked, tokens };
}

export function unmaskControlCodes(translated: string, tokens: string[]): string {
  return translated.replace(/\[\[\s*C(\d+)\s*\]\]/gi, (full, idxStr) => {
    const idx = Number(idxStr);
    return Number.isInteger(idx) && idx >= 0 && idx < tokens.length
      ? tokens[idx]
      : full;
  });
}

export function verifyAllTokensRestored(orig: string, restored: string): boolean {
  const origCodes = orig.match(CONTROL_CODE_REGEX) ?? [];
  const restCodes = restored.match(CONTROL_CODE_REGEX) ?? [];
  if (origCodes.length !== restCodes.length) return false;
  return origCodes.every((code, i) => restCodes.includes(code));
}
```

---

## 6. قاموس الكلمات والرموز التي يتجاهلها المترجم (Do-Not-Translate Glossary)

يجب أن يحتفظ التطبيق بهذه القائمة داخلياً ولا يرسلها للترجمة أو يستبدلها إذا ظهرت بمفردها:

### 6.1 اختصارات الألعاب والنظام (تُترك كما هي)
```text
HP, MP, EN, TP, EXP, XP, LVL, Lvl, ESC, d10, (I), 10TP, 1B2D, 2B1D
```

### 6.2 أوامر الإضافات (code `356`) — الكلمة الأولى (البادئة)
```text
CallEvent, HideChoice, DisableChoice, TALENT, BUST, clear_all_weathers,
TurnFollower, clear_aex, StealthMode, weather, AllowEventMovement,
ForceAdvantage, erase_bgs, MoveFollower, StopEventMovement,
AddCommonEventMenu, KeepMoving, Follower, Wait, HEALTH,
hide_treasure_popup, show_treasure_popup, MC, SetActiveQuest,
Chyos_NotifyArrow, KultistenProduktion, KultistenVerschieben,
KultistenPassivProduktion, KultistenSammeln, ChoiceRowMax, Overlay,
AUTOSAVE, OpenSynthesis, HideMiniLabel, StopPlayerMovement, CAM,
SwapPartyMembers
```
- **استثناءات `356` التي قد تحمل نصاً ظاهراً للاعب**:
  - `Notify::...` (**3,611 مرة**): أبقِ البادئة والأيقونة كما هي، وترجم الرسالة الظاهرة فقط.
  - `PopUp Icon <target> <iconId> <Label+N> <x> <y>` (**53 مرة**): أبقِ المعاملات الرقمية والأيقونة كما هي.
  - `Quest ...` (**2,213 مرة**): أغلبها أرقام ومعرّفات مهام (`Quest Set`, `Quest Add`, `Quest 25`) → تُترك كما هي تماماً.

### 6.3 وسوم الملاحظات (`note` Notetags) — يُمنع ترجمتها
```text
<light>, <light_radius>, <light_flickle>, <light_color>,
<Encounter Direction Lock>, <Copy Event>, <Not Independent Item>,
<Save Event Location>, <Synthesis Ingredients>, <Cannot Sell>,
<ground>, <Menu Category>, <par>, <On Creation Eval>,
<Custom Synthesis Effect>, <Break Shields>, <Break Shield>,
<Equip Requirement>, <Sideview Show Shadow>, <Maximum Level>,
<Minimum Level>, <Breathing>, <Positive Level Fluctuation>,
<Negative Level Fluctuation>, <No Augment Slots>, <Augment Slots>,
<Upgrade Slots>, <Weapon Image>, <target action>, <setup action>,
<Equip Set>, <Disable Tint Screen>, <Stealth Regions>,
<Item Recipe>, <Weapon Recipe>, <Armor Recipe>, <Cannot Rename>,
<fogName>, <fogOpacity>, <fogBlend>, <fogDuration>, <xMove>,
<Cooldown>, <ColdResist>, <Custom Class Parameters>, <Equip Slot>
```
- **الاستثناء الوحيد**: `<Help Description>` (46 مرة) — يُترجم المحتوى الداخلي بين وسم الفتح والإغلاق فقط.

### 6.4 كلمات ومفاتيح مطور داخلية (يُمنع ترجمتها عند ظهورها منفردة)
```text
EndDialogue, ErasePictures, ResetEnemy, Craft, nobody, blocked, Intro
```

---

## 7. الفلاتر الداخلية المخفية (بديل الفلاتر الظاهرة المعطّلة)

المطلوب في تحديث التطبيق على **Google AI Studio Build**:
1. **إزالة** جميع حقول/مربعات اختيار الفلاتر المعطّلة من واجهة المستخدم (UI) حتى تصبح الواجهة نظيفة وبسيطة.
2. **تشغيل الفلاتر التالية تلقائياً وبصمت داخل الكود** (لا تظهر للمستخدم):

### 7.1 فلاتر ما قبل الترجمة (Pre-Translation Internal Filters)

```ts
const SKIP_EXACT_SET = new Set([
  "HP", "MP", "EN", "TP", "EXP", "XP", "LVL", "Lvl", "ESC", "d10",
  "(I)", "10TP", "1B2D", "2B1D", "Craft", "EndDialogue",
  "ErasePictures", "ResetEnemy"
]);

const ARABIC_RE = /[\u0600-\u06FF]/;
const LATIN_RE = /[A-Za-z]/;
const SHAPED_ARABIC_RE = /[\uFE70-\uFEFF]/;
const ONLY_SYMBOLS_OR_NUMS_RE = /^[\d\s.,!?;:\-–—'"()[\]{}<>\/\\|+*&%$#@=~`^]+$/;

export function shouldSkipInternally(rawText: string): boolean {
  if (!rawText || typeof rawText !== "string") return true;
  const trimmed = rawText.trim();
  if (!trimmed) return true;

  // 1. تجاهل إذا كان في قاموس المصطلحات الثابتة
  if (SKIP_EXACT_SET.has(trimmed)) return true;

  // 2. إخفاء جميع رموز المحرك مؤقتاً لفحص النص الحقيقي فقط
  const stripped = trimmed
    .replace(CONTROL_CODE_REGEX, "")
    .replace(/<[^>]+>/g, "")
    .trim();

  // 3. تجاهل السطر إذا كان فارغاً بعد إزالة الرموز
  if (!stripped) return true;

  // 4. تجاهل الأسطر الرقمية أو الرمزية فقط (مثل "...", "---", "123")
  if (ONLY_SYMBOLS_OR_NUMS_RE.test(stripped)) return true;

  // 5. تجاهل الأسطر التي لا تحتوي على أحرف إنجليزية أصلاً
  if (!LATIN_RE.test(stripped)) return true;

  // 6. تجاهل النصوص المترجمة للعربية مسبقاً (ما لم تحتوِ إنجليزية غير مقنّعة)
  if (ARABIC_RE.test(stripped) && !/[A-Za-z]{3,}/.test(stripped)) return true;

  // 7. تجاهل الأسطر البرمجية (JS / camelCase داخلي بدون مسافات)
  if (!stripped.includes(" ") && /^[a-z]+[A-Z][A-Za-z0-9_]*$/.test(stripped)) return true;

  return false;
}
```

### 7.2 فلاتر ما بعد الترجمة والتحقق الذاتي (Post-Translation Auto-Validation)

تعمل داخلياً بعد رجوع النص من نموذج الترجمة:
1. **استرجاع الرموز**: تشغيل `unmaskControlCodes` وتعديل أي مسافات غريبة حول `[[C0]]`.
2. **التحقق من تطابق الرموز**: استدعاء `verifyAllTokensRestored(orig, restored)`. إذا فقد النموذج أي رمز (`\n[1]`, `\c[2]`, `\i[5]`، إلخ) ← أعد محاولة ترجمة **ذلك السطر وحده** تلقائياً أو ارجع النص الأصلي بدلاً من إتلاف الملف.
3. **منع التشكيل/العكس المسبق**: إذا ظهر أي حرف في النطاق `\uFE70-\uFEFF` ← ارفض التحويل وأعد التنظيف.
4. **إصلاح علامات الترقيم وتوافق `translate.saveeditonline.com`** (عند تصدير `.txt`):
   - حذف أي أسطر فارغة أو مسافات `tab` قبل الفاصل `---------N`.
   - استبدال الشرطات المتكررة داخل البلوك بـ `=`.
   - استبدال السطر الذي يحتوي على `-` مفردة بشرطة طويلة `—`.
5. **ذاكرة تخزين مؤقت (Deduplication Cache)**: خزّن كل جملة مُترجمة (`maskedText + speakerGender` → `translatedMaskedText`). الجمل والأسماء المتكررة تُترجم مرة واحدة فقط، مما يقلل التكلفة والوقت بشكل كبير.

---

## 8. قواعد البرومبت الداخلي للنموذج (System Prompt Template)

استخدم هذه التعليمات الثابتة داخل التطبيق عند إرسال دفعات الترجمة:

```text
You are an expert RPG Maker MV game localizer translating English game text into natural, readable Arabic (Unicode).
Rules:
1. Output normal readable Arabic text. NEVER reverse, reshape, or use Arabic Presentation Forms (\uFE70-\uFEFF).
2. Preserve EVERY placeholder token like [[C0]], [[C1]], [[C2]] EXACTLY as written — do not translate, drop, duplicate, or reorder them out of place.
3. Respect the provided speakerGender and listenerGender strictly for Arabic verb/pronoun/adjective agreement.
4. Keep technical tokens unchanged: HP, MP, EN, TP, EXP, XP, ESC, d10, (I).
5. Preserve item/array ordering and return STRICT valid JSON matching the input IDs.
6. Translate concisely so dialogue fits RPG Maker MV message boxes naturally.
```

---

## 9. نص جاهز للنسخ واللصق في Google AI Studio Build

```text
Update this RPG Maker MV Arabic translation web app using the attached RPGM_MV_Arabic_Translation_Spec.md as the exact engineering specification:

1. Remove all broken/unused filter controls and toggles from the UI. Move ALL filtering logic into silent internal pre-translation and post-translation modules (`shouldSkipInternally`, `maskControlCodes`, `unmaskControlCodes`, `verifyAllTokensRestored`).
2. Fix the extraction pipeline for RPG Maker MV (`code 101` has 4 params, no `params[4]` speaker name). Merge consecutive `401` lines into a single block before translating, strip leading speaker tags (`\n<\n[ID]>`, `\nd<\n[ID]>`, `\nt<\n[ID]>`) before translation, and re-attach them cleanly after.
3. Update the control-code regex so angle-bracket tags (`\n<...>`, `\nd<...>`, `\nt<...>`) are ALWAYS masked BEFORE bracket tags (`\n[...]`, `\c[...]`, `\i[...]`, `\ii[...]`, `\iw[...]`, `\ia[...]`, `\is[...]`, `\m[...]`, `\v[...]`, `\BST[...]`), single-char codes (`\.`, `\|`, `\{`, `\}`, `\c`, `\n`, `\!`, `\G`), and `%1/%2/%3/%b`.
4. Implement the priority-based gender detector (speaker tag -> normalized `faceName` stripping leading/trailing digits -> `Actors.json` map -> previous message context) and pass `speakerGender` and `listenerGender` in every translation batch request.
5. Add deduplication caching keyed by `(maskedText, speakerGender)` and skip all 9 unchanged engine JSON files plus non-translatable DB/notetag/plugin-command entries listed in Section 6.
6. Keep output strictly as normal readable Unicode Arabic (never reshaped/reversed) compatible with `ArabicFix.js` on Android MaldiVes Player.
```
