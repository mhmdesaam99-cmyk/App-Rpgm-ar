<div dir="rtl" align="center">

# مترجم RPG Maker

**أداة أندرويد عربية لتعريب ألعاب RPG Maker MV / MZ (ملفات `data/*.json` وملفات `.txt`) بمحرك محلي مستقل داخل الجهاز دون الحاجة لمفتاح API أو إنترنت بعد تحميل حزمة اللغة.**

[![Download APK](https://img.shields.io/badge/Download-APK_Android-14B8A6?style=for-the-badge&logo=android&logoColor=white)](https://github.com/mhmdesaam99-cmyk/App-Rpgm-ar/releases/latest/download/RPGM-Translator-latest.apk)
[![Latest Release](https://img.shields.io/badge/Releases-Latest_Version-1E293B?style=for-the-badge&logo=github&logoColor=white)](https://github.com/mhmdesaam99-cmyk/App-Rpgm-ar/releases/latest)

**[اضغط هنا لتحميل التطبيق مباشرة (RPGM-Translator-latest.apk)](https://github.com/mhmdesaam99-cmyk/App-Rpgm-ar/releases/latest/download/RPGM-Translator-latest.apk)**

</div>

---

<div dir="rtl">

## التحميل المباشر (ملف APK مباشر — غير مضغوط في ZIP)

يمكن لأي شخص تحميل أحدث نسخة كملف `.apk` مباشر **بدون حساب GitHub وبدون فك ضغط**:

1. الضغط على زر **Download APK** بالأعلى (أو [رابط صفحة أحدث إصدار](https://github.com/mhmdesaam99-cmyk/App-Rpgm-ar/releases/latest)).
2. من القائمة الجانبية في صفحة المستودع الرئيسية تحت قسم **Releases** ← اختر **Latest** ← اضغط على ملف `RPGM-Translator-latest.apk`.

> **ملاحظة مهمة:** لا تضغط على زر **Code → Download ZIP** لأن ذلك يحمّل ملفات الشفرة المصدرية وليس التطبيق.

- **متطلبات التشغيل:** Android 7.0 (API 24) أو أحدث.
- **التوقيع والتوافق:** موقّع بأنظمة **V1 + V2 + V3** ومفحوص تلقائياً قبل النشر لتفادي خطأ تحليل الحزمة.
- **الحجم التقريبي:** ~42 ميجابايت.

### طريقة التثبيت على الهاتف
1. حمّل ملف `RPGM-Translator-latest.apk` (تأكد أن اسمه ينتهي بـ `.apk` وليس `.zip`).
2. افتح الملف من مدير الملفات أو إشعارات المتصفح.
3. إذا طلب الهاتف السماح بـ **«تثبيت التطبيقات غير المعروفة»** فوافق، ثم اضغط **تثبيت**.

---

## أبرز المميزات

- **مترجم محلي مستقل داخل الجهاز (ML Kit):** يعمل بدون إنترنت وبدون مفتاح API بعد تحميل حزمة اللغة مرة واحدة، مع وضع احتياطي فوري (**المعجم المحلي فقط**).
- **ذاكرة ترجمة دائمة (Translation Memory):** تتعلم من تعديلاتك اليدوية ولا تستبدلها أبداً بالترجمة الآلية، مع دعم التصدير والاستيراد بصيغة `.txt` ومسح مؤكد.
- **تحسينات جودة العربية:** تقسيم ذكي للحوارات الطويلة، منقّح عربي لعلامات الترقيم (`،` `؟` `؛`) يحمي الأكواد والأرقام والمسارات، وقاموس مدمج يضم أكثر من **400 عبارة** للألعاب وقوائم القتال.
- **قواعد تصحيح ما بعد الترجمة:** استيراد ملف `.txt` بصيغة `خطأ = صواب` مع معاينة عدد المواضع المتأثرة وكشف التعارض وإمكانية تفعيل أو تعطيل كل قاعدة.
- **شاشة مراجعة وتعديل سريعة:** بحث فوري في الإنجليزية والعربية، فلاتر (الكل · تنبيهات · معدّل يدوياً · مشكوك فيه · غير مترجم)، تراجع لآخر **20 تعديلاً**، وفحص فوري لرموز تحكم RPG Maker (`\N[1]`، `\C[18]`...).
- **دعم مرن للملفات:** استيراد مجلد `data` أو ملف `.zip` أو ملفات `.json` و`.txt`، مع حفظ التقدم والاستئناف الكامل، وخيارات اختيارية للمترجم القياسي ومفتاحي Gemini وOpenAI عند الحاجة.

---

## البناء من المصدر (للمطورين)

```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

</div>
