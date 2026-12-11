package com.cryptobot.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Release-only регрессия: JNI ONNX не переносит переименование Java API утилитой R8. */
class IhgOnnxJniContractTest {
    @Test
    fun releaseKeepsCompleteOnnxJniApi() {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val candidates = listOf(
            File(cwd, "app/proguard-rules.pro"),
            File(cwd, "proguard-rules.pro"),
        )
        val rules = candidates.firstOrNull { it.isFile }?.readText()
            ?: error("app/proguard-rules.pro not found from $cwd")
        val keep = Regex(
            "(?m)^\\s*-keep(?:,includedescriptorclasses)?\\s+class\\s+" +
                "ai\\.onnxruntime\\.\\*\\*\\s*\\{\\s*\\*\\s*;\\s*}\\s*$",
        )
        assertTrue(
            "ONNX Runtime Java API must be kept verbatim: native JNI uses hard-coded " +
                "class, constructor and field names",
            keep.containsMatchIn(rules),
        )
    }
}
