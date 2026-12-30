package com.kraata.harmony.viewmodels

class MemoryConfirmation {
    data class Request(val tool: String, val fact: String) {
        val confirmation: String
            get() = when (tool) {
                "remember_user_fact" -> "CONFIRMAR GUARDAR"
                "forget_user_fact" -> "CONFIRMAR OLVIDAR"
                else -> "CONFIRMAR BORRAR TODA MI MEMORIA"
            }
    }

    private var pending: Request? = null

    fun propose(tool: String, fact: String): String {
        require(tool in setOf("remember_user_fact", "forget_user_fact", "clear_user_memory"))
        if (tool != "clear_user_memory") UserMemoryStore.validateFact(fact)
        val request = Request(tool, fact)
        pending = request
        val action = when (tool) {
            "remember_user_fact" -> "Guardar este dato: $fact"
            "forget_user_fact" -> "Olvidar este dato: $fact"
            else -> "Borrar TODOS los datos guardados sobre ti"
        }
        return "$action\nEscribe ${request.confirmation} para autorizarlo. Cualquier otro mensaje cancela esta propuesta."
    }

    fun consume(message: String): Request? {
        val request = pending
        pending = null
        return request?.takeIf { message.trim().equals(it.confirmation, ignoreCase = true) }
    }

    fun clear() {
        pending = null
    }
}
