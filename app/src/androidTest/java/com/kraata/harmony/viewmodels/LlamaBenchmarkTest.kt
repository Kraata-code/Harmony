/*
 * Copyright (C) 2026 Harmony Project
 *
 * SPDX-License-Identifier: GPL-3.0
 */

package com.kraata.harmony.viewmodels

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bench del build debug sin UI: llama a LlamaBridge directo y mide por fase
 * wall time, CPU consumida (jiffies) y picos de memoria (VmHWM).
 *
 * Los tok/s de prefill y decode los imprime la capa nativa (tag LlamaJNI)
 * durante cada generateText; capturalos con logcat en paralelo.
 */
@RunWith(AndroidJUnit4::class)
class LlamaBenchmarkTest {

    private fun vmKb(field: String): Long =
        File("/proc/self/status")
            .readLines()
            .first { it.startsWith("$field:") }
            .split(Regex("\\s+"))[1]
            .toLong()

    // utime+stime; el campo comm puede contener espacios, por eso se salta tras el ultimo parentesis
    private fun cpuJiffies(): Long {
        val after = File("/proc/self/stat").readText().substringAfterLast(')').trim()
        val fields = after.split(Regex("\\s+"))
        return fields[11].toLong() + fields[12].toLong()
    }

    @Test
    fun benchPrefillDecode() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue("JNI library not loaded", LlamaBridge.isNativeLibraryLoaded())
        val bridge = LlamaBridge()

        val cpuPeak = doubleArrayOf(0.0)
        val sampling = AtomicBoolean(true)
        val sampler = Thread {
            var lastJiffies = cpuJiffies()
            var lastTime = SystemClock.uptimeMillis()
            while (sampling.get()) {
                Thread.sleep(100)
                val now = SystemClock.uptimeMillis()
                val jiffies = cpuJiffies()
                val wallMs = now - lastTime
                if (wallMs > 0) {
                    // 100 jiffies/segundo (USER_HZ): jiffies delta * 1000 / wallMs = % de CPU
                    val pct = (jiffies - lastJiffies) * 1000.0 / wallMs
                    if (pct > cpuPeak[0]) cpuPeak[0] = pct
                }
                lastJiffies = jiffies
                lastTime = now
            }
        }
        sampler.start()

        fun phase(name: String, block: () -> Unit) {
            cpuPeak[0] = 0.0
            val hwmBefore = vmKb("VmHWM")
            val jiffiesBefore = cpuJiffies()
            val t0 = SystemClock.elapsedRealtime()
            block()
            val wallMs = SystemClock.elapsedRealtime() - t0
            val cpuMs = (cpuJiffies() - jiffiesBefore) * 10
            val hwmAfter = vmKb("VmHWM")
            println(
                "BENCH $name | wall=${wallMs}ms | cpu=${cpuMs}ms | picoCPU=${String.format("%.0f", cpuPeak[0])}%" +
                    " | picoMem=+${(hwmAfter - hwmBefore) / 1024}MB | rss=${hwmAfter / 1024}MB"
            )
        }

        phase("initRuntime") {
            bridge.initRuntime(ctx.applicationInfo.nativeLibraryDir)
        }

        phase("prepareModel") {
            ModelManager.prepareModel(ctx)
        }

        var modelPath = ""
        phase("initModel") {
            modelPath = ModelManager.prepareModel(ctx)
            assertTrue(
                "initModel failed",
                bridge.initModel(modelPath, LlamaEngine.CONTEXT_LENGTH_TOKENS, "")
            )
        }

        val prompts = listOf(
            "Hola, como estas?" to 80,
            "Cuenta un chiste corto." to 80,
            // Generacion larga: separa coste fijo por llamada de coste marginal por token
            "Escribe un cuento largo sobre un robot que aprende a tocar la guitarra." to 256
        )
        for ((prompt, maxTokens) in prompts) {
            phase("generate \"$prompt\" maxTokens=$maxTokens") {
                val response = bridge.generateText(prompt, maxTokens)
                assertTrue("Empty response", response.isNotBlank())
                println("BENCH response($prompt): ${response.take(80)}")
            }
        }

        sampling.set(false)
        sampler.join(500)
        println("BENCH done | rss=${vmKb("VmRSS") / 1024}MB | hwm=${vmKb("VmHWM") / 1024}MB")
    }
}