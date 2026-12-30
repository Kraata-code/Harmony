package com.kraata.harmony.viewmodels

import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

class UserMemoryStore(filesDir: File) {
    private val file = File(File(filesDir, "ai"), "USER.md")
    private val atomicFile = AtomicFile(file)

    @Synchronized
    fun read(): String {
        return try {
            atomicFile.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: FileNotFoundException) {
            write(EMPTY_MEMORY)
            atomicFile.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
    }

    @Synchronized
    fun promptContent(): String = promptContent(factsFrom(read()))

    @Synchronized
    fun remember(fact: String): Update {
        val normalizedFact = normalizeFact(fact)
        val current = read()
        val facts = factsFrom(current)
        if (facts.any { it.equals(normalizedFact, ignoreCase = true) }) {
            return Update(promptContent(facts), changed = false)
        }

        val updated = render(facts + normalizedFact)
        require(updated.length <= MAX_MEMORY_CHARACTERS) { "La memoria está llena; elimina algún dato antes." }
        write(updated)
        return Update(promptContent(facts + normalizedFact), changed = true)
    }

    @Synchronized
    fun forget(fact: String): Update {
        val normalizedFact = normalizeFact(fact)
        val current = read()
        val facts = factsFrom(current)
        val updatedFacts = facts.filterNot { it.equals(normalizedFact, ignoreCase = true) }
        if (facts.size == updatedFacts.size) return Update(promptContent(facts), changed = false)

        val updated = render(updatedFacts)
        write(updated)
        return Update(promptContent(updatedFacts), changed = true)
    }

    @Synchronized
    fun clear(): Update {
        val current = read()
        if (factsFrom(current).isEmpty()) return Update("", changed = false)
        write(EMPTY_MEMORY)
        return Update("", changed = true)
    }

    private fun write(content: String) {
        file.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs()) {
                throw IOException("No se pudo crear el directorio de memoria")
            }
        }

        val stream = atomicFile.startWrite()
        try {
            stream.write(content.toByteArray(Charsets.UTF_8))
            atomicFile.finishWrite(stream)
        } catch (e: Exception) {
            atomicFile.failWrite(stream)
            throw e
        }
    }

    private fun normalizeFact(fact: String): String {
        val normalized = fact.replace(Regex("\\s+"), " ").trim()
        require(normalized.isNotEmpty()) { "No hay ningún dato que guardar." }
        require(normalized.length <= MAX_FACT_CHARACTERS) { "El dato es demasiado largo." }
        validateFact(normalized)
        return normalized
    }

    private fun factsFrom(content: String): List<String> = content.lineSequence()
        .map(String::trim)
        .filter { it.startsWith("- ") }
        .map { it.removePrefix("- ").trim() }
        .filter(String::isNotEmpty)
        .toList()

    private fun promptContent(facts: List<String>): String = facts.joinToString("\n") { "- $it" }

    private fun render(facts: List<String>): String = buildString {
        append(EMPTY_MEMORY)
        if (facts.isNotEmpty()) {
            append(facts.joinToString(separator = "\n", prefix = "", postfix = "\n") { "- $it" })
        }
    }

    data class Update(val content: String, val changed: Boolean)

    companion object {
        fun validateFact(fact: String) {
            require(fact.isNotBlank() && fact.length <= MAX_FACT_CHARACTERS) { "Dato vacío o demasiado largo." }
            require(!SPECIAL_TOKEN.containsMatchIn(fact)) { "El dato contiene un token no permitido." }
            require(!SENSITIVE_DATA.containsMatchIn(fact)) { "No guardo contraseñas, tokens ni datos de pago." }
        }

        // shortcut: detecta formatos comunes, no puede identificar todos los secretos sin contexto humano.
        private val SENSITIVE_DATA = Regex(
            """password|contrase[nñ]a|api[_ -]?key|token|secret|cvv|cvc|iban|tarjeta|card number|(?:\d[ -]?){13,19}|-----BEGIN|sk-[a-zA-Z0-9]|gh[pousr]_""",
            RegexOption.IGNORE_CASE,
        )
        const val MAX_FACT_CHARACTERS = 240
        const val MAX_MEMORY_CHARACTERS = 3_000
        const val EMPTY_MEMORY = "# Memoria del usuario\n\n"
        val SPECIAL_TOKEN = Regex("<\\|[^|]{1,64}\\|>")
    }
}
