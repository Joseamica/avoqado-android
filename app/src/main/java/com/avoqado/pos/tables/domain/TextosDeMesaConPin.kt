package com.avoqado.pos.tables.domain

/**
 * Permisos 4e-5 (hz:1c2e2347:D7): los avisos propios del PIN de gerente en Mesas. Los demás ya existen y se reúsan
 * (`TextosPedidosEnLinea.PIN_SIN_RED`, [NO_SE_PUDO_CONFIRMAR]).
 */
object TextosDeMesaConPin {
    const val CAMBIOS_SIN_SUBIR = "Esta mesa tiene cambios sin sincronizar. Pide la autorización cuando terminen de subir."
    const val EFECTIVO_POR_REVISAR = "Esta cuenta tiene un efectivo por revisar. Que un gerente lo revise primero."
    const val CUENTA_CAMBIO = "La cuenta cambió mientras se autorizaba. Revísala y pide el PIN otra vez."

    /** Lo que lee el gerente en el teclado al autorizar «+ Abrir cuenta». */
    fun abrirCuenta(nombre: String): String = "Abrir la cuenta «$nombre»"
}
