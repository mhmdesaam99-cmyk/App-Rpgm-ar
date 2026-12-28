package com.example.engine

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Lightweight, zero-Android-dependency binary header inspector for GGUF v1/v2/v3 files.
 * Reads only the magic bytes, version, and top metadata entries (architecture & model name)
 * without mapping or loading multi-gigabyte tensor weights into memory.
 */
object GgufHeaderReader {

    // "GGUF" in little-endian ASCII: 0x47 0x47 0x55 0x46
    private const val GGUF_MAGIC_BYTES = "GGUF"
    private const val MAX_METADATA_SCAN_ENTRIES = 64
    private const val MAX_STRING_BYTES = 8_192
    private const val MAX_ARRAY_SKIP_ITEMS = 2_000_000

    // Known architectures supported in modern llama.cpp Android builds (incl. llamacpp-kotlin 0.5.3)
    val KNOWN_SUPPORTED_ARCHITECTURES = setOf(
        "hunyuan-dense",
        "hunyuan-moe",
        "llama",
        "qwen2",
        "qwen2moe",
        "qwen3",
        "qwen3moe",
        "gemma",
        "gemma2",
        "gemma3",
        "phi2",
        "phi3",
        "mistral",
        "starcoder2",
        "internlm2",
        "deepseek2",
        "chatglm",
        "bloom",
        "mpt",
        "falcon",
        "stablelm",
        "command-r",
        "cohere2",
        "smollm"
    )

    data class GgufMetadata(
        val version: Int,
        val architecture: String,
        val modelName: String
    ) {
        val isKnownSupported: Boolean
            get() = architecture.isBlank() ||
                architecture.lowercase() in KNOWN_SUPPORTED_ARCHITECTURES
    }

    fun isGgufMagic(firstFourBytes: ByteArray): Boolean {
        if (firstFourBytes.size < 4) return false
        return firstFourBytes[0] == 'G'.code.toByte() &&
            firstFourBytes[1] == 'G'.code.toByte() &&
            firstFourBytes[2] == 'U'.code.toByte() &&
            firstFourBytes[3] == 'F'.code.toByte()
    }

    fun readFromFile(file: File): Result<GgufMetadata> {
        if (!file.exists() || !file.isFile) {
            return Result.failure(IllegalArgumentException("ملف النموذج غير موجود."))
        }
        return try {
            FileInputStream(file).use { fis ->
                BufferedInputStream(fis, 64 * 1024).use { bis ->
                    readFromStream(bis)
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun readFromStream(input: InputStream): Result<GgufMetadata> {
        val dis = DataInputStream(input)
        return try {
            val magic = ByteArray(4)
            dis.readFully(magic)
            if (!isGgufMagic(magic)) {
                return Result.failure(IllegalArgumentException("الملف المختار ليس بصيغة GGUF صالحة."))
            }

            val version = readUInt32LE(dis)
            if (version !in 1..3) {
                return Result.failure(IllegalArgumentException("إصدار GGUF غير مدعوم: v$version"))
            }

            // Skip tensor count (u64 in v2/v3, u32 in v1)
            if (version == 1) {
                readUInt32LE(dis)
            } else {
                readUInt64LE(dis)
            }
            val kvCountLong = if (version == 1) {
                readUInt32LE(dis).toLong() and 0xFFFFFFFFL
            } else {
                readUInt64LE(dis)
            }
            val kvLimit = kvCountLong.coerceIn(0L, MAX_METADATA_SCAN_ENTRIES.toLong()).toInt()

            var architecture = ""
            var modelName = ""

            for (i in 0 until kvLimit) {
                val key = readGgufString(dis, version) ?: break
                val valueType = readUInt32LE(dis)

                when (key) {
                    "general.architecture" -> {
                        if (valueType == TYPE_STRING) {
                            architecture = readGgufString(dis, version).orEmpty().trim()
                        } else {
                            skipValue(dis, valueType, version)
                        }
                    }

                    "general.name" -> {
                        if (valueType == TYPE_STRING) {
                            modelName = readGgufString(dis, version).orEmpty().trim()
                        } else {
                            skipValue(dis, valueType, version)
                        }
                    }

                    else -> {
                        if (!skipValue(dis, valueType, version)) break
                    }
                }

                if (architecture.isNotEmpty() && modelName.isNotEmpty()) {
                    break
                }
            }

            Result.success(
                GgufMetadata(
                    version = version,
                    architecture = architecture.ifBlank { "unknown" },
                    modelName = modelName
                )
            )
        } catch (_: EOFException) {
            Result.failure(IllegalArgumentException("ترويسة ملف GGUF مقطوعة أو غير مكتملة."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun readGgufString(dis: DataInputStream, version: Int): String? {
        val lenLong = if (version == 1) {
            readUInt32LE(dis).toLong() and 0xFFFFFFFFL
        } else {
            readUInt64LE(dis)
        }
        if (lenLong < 0L || lenLong > 64L * 1024L * 1024L) return null
        val len = lenLong.toInt()
        if (len > MAX_STRING_BYTES) {
            skipFully(dis, lenLong)
            return ""
        }
        val bytes = ByteArray(len)
        dis.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun skipValue(dis: DataInputStream, type: Int, version: Int): Boolean {
        when (type) {
            TYPE_UINT8, TYPE_INT8, TYPE_BOOL -> skipFully(dis, 1)
            TYPE_UINT16, TYPE_INT16 -> skipFully(dis, 2)
            TYPE_UINT32, TYPE_INT32, TYPE_FLOAT32 -> skipFully(dis, 4)
            TYPE_UINT64, TYPE_INT64, TYPE_FLOAT64 -> skipFully(dis, 8)
            TYPE_STRING -> {
                val lenLong = if (version == 1) {
                    readUInt32LE(dis).toLong() and 0xFFFFFFFFL
                } else {
                    readUInt64LE(dis)
                }
                if (lenLong < 0L || lenLong > 512L * 1024L * 1024L) return false
                skipFully(dis, lenLong)
            }
            TYPE_ARRAY -> {
                val elemType = readUInt32LE(dis)
                val count = if (version == 1) {
                    readUInt32LE(dis).toLong() and 0xFFFFFFFFL
                } else {
                    readUInt64LE(dis)
                }
                if (count < 0L || count > MAX_ARRAY_SKIP_ITEMS) return false
                val fixedSize = fixedTypeSize(elemType)
                if (fixedSize != null) {
                    skipFully(dis, fixedSize.toLong() * count)
                } else {
                    for (j in 0 until count.toInt()) {
                        if (!skipValue(dis, elemType, version)) return false
                    }
                }
            }
            else -> return false
        }
        return true
    }

    private fun fixedTypeSize(type: Int): Int? = when (type) {
        TYPE_UINT8, TYPE_INT8, TYPE_BOOL -> 1
        TYPE_UINT16, TYPE_INT16 -> 2
        TYPE_UINT32, TYPE_INT32, TYPE_FLOAT32 -> 4
        TYPE_UINT64, TYPE_INT64, TYPE_FLOAT64 -> 8
        else -> null
    }

    private fun skipFully(dis: DataInputStream, count: Long) {
        var remaining = count
        while (remaining > 0L) {
            val skipped = dis.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                if (dis.read() == -1) throw EOFException()
                remaining -= 1L
            }
        }
    }

    private fun readUInt32LE(dis: DataInputStream): Int {
        val buf = ByteArray(4)
        dis.readFully(buf)
        return ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).int
    }

    private fun readUInt64LE(dis: DataInputStream): Long {
        val buf = ByteArray(8)
        dis.readFully(buf)
        return ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).long
    }

    private const val TYPE_UINT8 = 0
    private const val TYPE_INT8 = 1
    private const val TYPE_UINT16 = 2
    private const val TYPE_INT16 = 3
    private const val TYPE_UINT32 = 4
    private const val TYPE_INT32 = 5
    private const val TYPE_FLOAT32 = 6
    private const val TYPE_BOOL = 7
    private const val TYPE_STRING = 8
    private const val TYPE_ARRAY = 9
    private const val TYPE_UINT64 = 10
    private const val TYPE_INT64 = 11
    private const val TYPE_FLOAT64 = 12
}
