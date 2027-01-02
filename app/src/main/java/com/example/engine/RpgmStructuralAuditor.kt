package com.example.engine

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pre-export structural integrity auditor for translated RPG Maker MV/MZ JSON files.
 *
 * Verifies that exported JSON remains parseable, preserves root/event array dimensions,
 * and leaves protected non-target technical fields completely unchanged.
 */
object RpgmStructuralAuditor {

    private val PROTECTED_FIELDS = setOf(
        "id",
        "code",
        "indent",
        "note",
        "characterName",
        "faceName",
        "battlerName"
    )

    sealed class AuditResult {
        data object Valid : AuditResult()
        data class Invalid(val fileName: String, val reason: String) : AuditResult()
    }

    /**
     * Compares [translatedJson] structurally against [originalJson] for [fileName].
     * Non-JSON files are ignored and return [AuditResult.Valid].
     */
    fun auditJson(
        fileName: String,
        originalJson: String,
        translatedJson: String
    ): AuditResult {
        if (!PlainTextParser.isJsonFile(fileName)) return AuditResult.Valid

        val cleanOrig = stripBom(originalJson).trim()
        val cleanTrans = stripBom(translatedJson).trim()

        if (cleanTrans.isEmpty()) {
            return AuditResult.Invalid(fileName, "الملف الناتج فارغ ولا يحتوي على بيانات JSON صالحة.")
        }

        val origRoot = parseRoot(cleanOrig)
            ?: return AuditResult.Valid // Cannot structurally compare against an unparseable source

        val transRoot = parseRoot(cleanTrans)
            ?: return AuditResult.Invalid(fileName, "فشل تحليل JSON الناتج (صيغة تالفة أو ناقصة).")

        if (origRoot::class != transRoot::class) {
            return AuditResult.Invalid(
                fileName,
                "تغير نوع الجذر الرئيسي (كان ${rootTypeLabel(origRoot)} وأصبح ${rootTypeLabel(transRoot)})."
            )
        }

        // Check root array length (database files, CommonEvents.json, MapInfos.json, etc.)
        if (origRoot is JSONArray && transRoot is JSONArray) {
            if (origRoot.length() != transRoot.length()) {
                return AuditResult.Invalid(
                    fileName,
                    "عدم تطابق عدد العناصر في المصفوفة الرئيسية (الأصلي: ${origRoot.length()}، الناتج: ${transRoot.length()})."
                )
            }
        }

        // Check Map*.json events array length specifically
        val baseName = RpgmJsonParser.normalizeBaseName(fileName)
        if (baseName.startsWith("map") && baseName != "mapinfos" &&
            origRoot is JSONObject && transRoot is JSONObject
        ) {
            val origEvents = origRoot.optJSONArray("events")
            val transEvents = transRoot.optJSONArray("events")
            if (origEvents != null && transEvents == null) {
                return AuditResult.Invalid(fileName, "تم حذف مصفوفة الأحداث (events) من ملف الخريطة.")
            }
            if (origEvents != null && transEvents != null && origEvents.length() != transEvents.length()) {
                return AuditResult.Invalid(
                    fileName,
                    "عدم تطابق عدد الأحداث في مصفوفة events (الأصلي: ${origEvents.length()}، الناتج: ${transEvents.length()})."
                )
            }
        }

        // Recursively verify protected technical fields and nested event/command array lengths
        val mismatch = compareNode(origRoot, transRoot, "$")
        return if (mismatch != null) {
            AuditResult.Invalid(fileName, mismatch)
        } else {
            AuditResult.Valid
        }
    }

    private fun compareNode(orig: Any?, trans: Any?, path: String): String? {
        return when {
            orig == null || orig === JSONObject.NULL -> {
                if (trans != null && trans !== JSONObject.NULL) {
                    "تغيرت قيمة فارغة (null) في المسار $path."
                } else {
                    null
                }
            }
            orig is JSONObject -> {
                if (trans !is JSONObject) {
                    return "تغير نوع الكائن في المسار $path."
                }
                for (field in PROTECTED_FIELDS) {
                    if (orig.has(field)) {
                        if (!trans.has(field)) {
                            return "تم حذف الحقل التقني المحمي «$field» في المسار $path."
                        }
                        if (!jsonValuesEqual(orig.opt(field), trans.opt(field))) {
                            return "تغيرت قيمة الحقل التقني المحمي «$field» في المسار $path."
                        }
                    } else if (trans.has(field)) {
                        return "تمت إضافة الحقل التقني المحمي «$field» بشكل غير متوقع في المسار $path."
                    }
                }
                val keys = orig.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (key in PROTECTED_FIELDS) continue
                    val origChild = orig.opt(key)
                    val transChild = trans.opt(key)
                    if (origChild is JSONObject || origChild is JSONArray) {
                        if (!trans.has(key)) {
                            return "تم حذف بنية البيانات «$key» في المسار $path."
                        }
                        val err = compareNode(origChild, transChild, "$path.$key")
                        if (err != null) return err
                    }
                }
                null
            }
            orig is JSONArray -> {
                if (trans !is JSONArray) {
                    return "تغير نوع المصفوفة في المسار $path."
                }
                if (path.endsWith(".list") && trans.length() >= orig.length()) {
                    return compareCommandList(orig, trans, path)
                }
                if (orig.length() != trans.length()) {
                    return "تغير طول المصفوفة في المسار $path (الأصلي: ${orig.length()}، الناتج: ${trans.length()})."
                }
                for (i in 0 until orig.length()) {
                    val origItem = orig.opt(i)
                    val transItem = trans.opt(i)
                    if (origItem is JSONObject || origItem is JSONArray || origItem === JSONObject.NULL) {
                        val err = compareNode(origItem, transItem, "$path[$i]")
                        if (err != null) return err
                    }
                }
                null
            }
            else -> null
        }
    }

    /**
     * Compares an RPG Maker event command list allowing only valid extra `401`/`405`
     * continuation commands (same code and indent, single string parameter) appended
     * immediately after the end of a matching `401`/`405` text block.
     */
    private fun compareCommandList(orig: JSONArray, trans: JSONArray, path: String): String? {
        if (trans.length() < orig.length()) {
            return "تغير طول المصفوفة في المسار $path (الأصلي: ${orig.length()}، الناتج: ${trans.length()})."
        }
        var i = 0
        var j = 0
        while (i < orig.length()) {
            if (j >= trans.length()) {
                return "تغير طول المصفوفة في المسار $path (الأصلي: ${orig.length()}، الناتج: ${trans.length()})."
            }
            val origItem = orig.opt(i)
            val transItem = trans.opt(j)
            if (origItem is JSONObject || origItem is JSONArray || origItem === JSONObject.NULL) {
                val err = compareNode(origItem, transItem, "$path[$i]")
                if (err != null) return err
            }
            val textCode = textContinuationCode(origItem)
            val origIndent = if (origItem is JSONObject && origItem.has("indent")) origItem.opt("indent") else null
            i++
            j++
            if (textCode != null && origIndent != null) {
                val nextOrig = if (i < orig.length()) orig.opt(i) else null
                val nextContinuesSameBlock = textContinuationCode(nextOrig) == textCode &&
                    nextOrig is JSONObject && nextOrig.has("indent") &&
                    jsonValuesEqual(nextOrig.opt("indent"), origIndent)
                if (!nextContinuesSameBlock) {
                    while (j < trans.length() && isValidExtraTextCommand(trans.opt(j), textCode, origIndent)) {
                        j++
                    }
                }
            }
        }
        if (j != trans.length()) {
            val extra = trans.opt(j)
            val extraDesc = when (extra) {
                is JSONObject -> "code=${extra.opt("code")}"
                null -> "null"
                else -> extra::class.simpleName ?: "unknown"
            }
            return "تغير طول المصفوفة في المسار $path بسبب عنصر إضافي غير متوقع ($extraDesc) عند الفهرس $j."
        }
        return null
    }

    private fun textContinuationCode(item: Any?): Int? {
        if (item !is JSONObject) return null
        val codeNum = item.opt("code") as? Number ?: return null
        val code = codeNum.toInt()
        return if (code == 401 || code == 405) code else null
    }

    private fun isValidExtraTextCommand(
        candidate: Any?,
        expectedCode: Int,
        expectedIndent: Any?
    ): Boolean {
        if (candidate !is JSONObject) return false
        val codeNum = candidate.opt("code") as? Number ?: return false
        if (codeNum.toInt() != expectedCode) return false
        if (!candidate.has("indent") || !jsonValuesEqual(candidate.opt("indent"), expectedIndent)) return false
        val keys = candidate.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key != "code" && key != "indent" && key != "parameters") return false
        }
        val params = candidate.optJSONArray("parameters") ?: return false
        if (params.length() != 1) return false
        return params.opt(0) is String
    }

    private fun jsonValuesEqual(a: Any?, b: Any?): Boolean {
        if (a === b) return true
        if (a == null || b == null) return false
        if (a === JSONObject.NULL || b === JSONObject.NULL) return a === b
        return when {
            a is Number && b is Number -> a.toString() == b.toString()
            a is JSONObject && b is JSONObject -> a.toString() == b.toString()
            a is JSONArray && b is JSONArray -> a.toString() == b.toString()
            else -> a == b
        }
    }

    private fun parseRoot(raw: String): Any? {
        return try {
            when {
                raw.startsWith("{") -> JSONObject(raw)
                raw.startsWith("[") -> JSONArray(raw)
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun rootTypeLabel(root: Any): String =
        if (root is JSONArray) "مصفوفة" else "كائن"

    private fun stripBom(text: String): String =
        if (text.startsWith("\uFEFF")) text.substring(1) else text
}
