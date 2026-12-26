package com.kraata.harmony.viewmodels

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryConfirmationTest {
    @Test
    fun confirmationIsSpecificSingleUseAndKeepsTheExactFact() {
        val confirmation = MemoryConfirmation()
        assertTrue(confirmation.propose("remember_user_fact", "Me gusta el jazz").contains("Me gusta el jazz"))
        assertNull(confirmation.consume("CONFIRMAR BORRAR TODA MI MEMORIA"))
        assertNull(confirmation.consume("CONFIRMAR GUARDAR"))
        confirmation.propose("remember_user_fact", "Me gusta el jazz")
        assertEquals("Me gusta el jazz", confirmation.consume("CONFIRMAR GUARDAR")?.fact)
        assertNull(confirmation.consume("CONFIRMAR GUARDAR"))
    }

    @Test
    fun clearingRequiresItsOwnConfirmationAndResetCancelsIt() {
        val confirmation = MemoryConfirmation()
        confirmation.propose("clear_user_memory", "")
        assertNull(confirmation.consume("sí"))
        confirmation.propose("clear_user_memory", "")
        confirmation.clear()
        assertNull(confirmation.consume("CONFIRMAR BORRAR TODA MI MEMORIA"))
    }

    @Test
    fun operationMustMatchTheUserRequest() {
        assertFalse(AIToolsViewModel.authorizesMemoryTool("Recuerda que me gusta el jazz", "clear_user_memory"))
        assertFalse(AIToolsViewModel.authorizesMemoryTool("Olvida que me gusta el jazz", "remember_user_fact"))
        assertTrue(AIToolsViewModel.authorizesMemoryTool("Borra toda mi memoria", "clear_user_memory"))
        assertFalse(AIToolsViewModel.authorizesMemoryTool("Borra mi memoria", "clear_user_memory"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsSensitiveFactsBeforeDisplayingThem() {
        MemoryConfirmation().propose("remember_user_fact", "Mi contraseña es un ejemplo")
    }
}
