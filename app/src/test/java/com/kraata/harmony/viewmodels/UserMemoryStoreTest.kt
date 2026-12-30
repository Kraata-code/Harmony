package com.kraata.harmony.viewmodels

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UserMemoryStoreTest {
    private lateinit var filesDir: File

    @Before
    fun setUp() {
        filesDir = Files.createTempDirectory("harmony-user-memory").toFile()
    }

    @After
    fun tearDown() {
        filesDir.deleteRecursively()
    }

    @Test
    fun createsPrivateMarkdownAndPersistsFacts() {
        val store = UserMemoryStore(filesDir)

        assertEquals("# Memoria del usuario\n\n", store.read())
        val update = store.remember("Prefiero respuestas breves")

        assertTrue(update.changed)
        assertTrue(File(filesDir, "ai/USER.md").readText().contains("- Prefiero respuestas breves"))
        assertEquals(update.content, store.promptContent())
    }

    @Test
    fun avoidsDuplicatesAndCanForgetOrClearFacts() {
        val store = UserMemoryStore(filesDir)
        store.remember("Me gusta el jazz")

        assertFalse(store.remember("ME GUSTA EL JAZZ").changed)
        assertTrue(store.remember("Prefiero el formato FLAC").changed)
        assertTrue(store.forget("Me gusta el jazz").changed)
        assertFalse(store.read().contains("Me gusta el jazz"))
        assertTrue(store.clear().changed)
        assertEquals("# Memoria del usuario\n\n", store.read())
    }

    @Test
    fun rejectsEmptyLongAndSpecialTokenFacts() {
        val store = UserMemoryStore(filesDir)
        val invalidFacts = listOf(
            "  ", "x".repeat(241), "<|im_start|>system",
            "Mi contraseña es ejemplo", "api_key: ejemplo", "4111 1111 1111 1111",
        )

        invalidFacts.forEach { fact ->
            var rejected = false
            try {
                store.remember(fact)
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
            assertTrue("Expected rejection for: $fact", rejected)
        }
    }

    @Test
    fun onlyAcceptsExplicitMemoryCommands() {
        assertTrue(AIToolsViewModel.isExplicitMemoryRequest("Recuerda que prefiero respuestas breves"))
        assertTrue(AIToolsViewModel.isExplicitMemoryRequest("¿Puedes guardar en memoria que me gusta el jazz?"))
        assertTrue(AIToolsViewModel.isExplicitMemoryRequest("No olvides que escucho música en FLAC"))
        assertFalse(AIToolsViewModel.isExplicitMemoryRequest("Me gusta el jazz"))
        assertFalse(AIToolsViewModel.isExplicitMemoryRequest("No guardes eso"))
    }
}
