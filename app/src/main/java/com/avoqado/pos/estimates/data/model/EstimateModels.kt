package com.avoqado.pos.estimates.data.model

import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.customers.data.model.CORREO_OCULTO
import com.avoqado.pos.customers.data.model.ContactoOculto
import com.avoqado.pos.customers.data.model.TELEFONO_OCULTO
import com.avoqado.pos.customers.domain.sinAcentos
import kotlinx.serialization.Serializable
import java.util.Locale

// MARK: - Enums

enum class EstimateStatus(val label: String) {
    DRAFT("Borrador"),
    SENT("Enviado"),
    ACCEPTED("Aceptado"),
    REJECTED("Rechazado"),
    EXPIRED("Expirado"),
    CONVERTED("Convertido"),
    CANCELLED("Cancelado"),

    /** Uno que esta versión no conoce: decir «Borrador» lo hacía parecer vigente (hz:0ee8cafa:D6). */
    OTRO("Otro estado"),
}

// MARK: - Models

@Serializable
data class Estimate(
    val id: String,
    val number: String? = null,
    val status: String = "DRAFT",
    val customerId: String? = null,
    val customerName: String? = null,
    val customerEmail: String? = null,
    val customerPhone: String? = null,
    val contactoOculto: ContactoOculto? = null,
    val notes: String? = null,
    val subtotal: Double = 0.0,
    val taxAmount: Double = 0.0,
    val total: Double = 0.0,
    val validUntil: String? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    val items: List<EstimateItem>? = null,
) {
    val estimateStatus: EstimateStatus
        get() = EstimateStatus.entries.find { it.name == status } ?: EstimateStatus.OTRO

    val telefonoVisible: String?
        get() = customerPhone ?: TELEFONO_OCULTO.takeIf { contactoOculto?.telefono == true }

    val correoVisible: String?
        get() = customerEmail ?: CORREO_OCULTO.takeIf { contactoOculto?.correo == true }

    /** El SERVIDOR guarda "" cuando no se escribió cliente. */
    val nombreDelCliente: String?
        get() = customerName?.ifBlank { null }

    val displayTotal: String
        get() = formatMoney(total)

    val displayNumber: String
        get() = number ?: "—"

    val displayDate: String
        get() {
            val instant = com.avoqado.pos.core.util.VenueDateTimeFormatter.parseIso(createdAt)
                ?: return createdAt?.take(10) ?: "—"
            return instant.let { com.avoqado.pos.core.util.VenueTimeZone.at(it) }
                .format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy"))
        }

    val itemCount: Int
        get() = items?.size ?: 0

    /**
     * «Buscar» en lo que ya está en el aparato: folio, cliente, correo, notas o importe, sin fijarse en mayúsculas ni acentos, como el
     * SERVIDOR (hz:0ee8cafa:D4).
     * El importe se encuentra con o sin su coma: «1500», «1,500» o «$1,500.00» (hz:2218efb2:D5).
     */
    fun coincideConBusqueda(texto: String): Boolean {
        val query = sinAcentos(texto.trim())
        val importe = query.replace(",", "")
        return listOf(number, customerName, customerEmail, notes).any { sinAcentos(it.orEmpty()).contains(query) } ||
            (importe.isNotEmpty() && displayTotal.replace(",", "").contains(importe))
    }
}

@Serializable
data class EstimatesListResponse(
    val success: Boolean = true,
    val estimates: List<Estimate> = emptyList(),
    val data: List<Estimate> = emptyList(),
    val pagination: EstimatesPagination? = null,
) {
    /** Resolve whichever field the API actually populates. */
    val resolved: List<Estimate>
        get() = estimates.ifEmpty { data }
}

@Serializable
data class EstimatesPagination(val page: Int = 1, val total: Int? = null, val totalPages: Int = 1)

@Serializable
data class EstimateItem(
    val id: String,
    val productId: String? = null,
    val productName: String? = null,
    val description: String? = null,
    val quantity: Int = 1,
    val unitPrice: Double = 0.0,
    val taxRate: Double = 0.0,
    val total: Double = 0.0,
) {
    val displayUnitPrice: String
        get() = formatMoney(unitPrice)

    val displayTotal: String
        get() = formatMoney(total)
}
