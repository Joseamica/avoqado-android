package com.avoqado.pos.inventory.waste.domain

import com.avoqado.pos.core.domain.textoDePlan
import com.avoqado.pos.inventory.waste.data.MotivoNoRegistrable

/**
 * Todo texto que el cajero ve en «Registrar merma», en UN archivo.
 *
 * 🔴 Es IDÉNTICO, carácter por carácter, a `TextosMerma.swift` de avoqado-ios: el script
 * `scripts/paridad-textos-merma.sh` compara los literales de los dos archivos y truena si
 * difiere uno. Por eso las plantillas llevan marcadores `{nombre}` y no interpolación: así el
 * literal es el mismo en Kotlin y en Swift.
 */
object TextosMerma {
    /** Llena `{plan}`. Si ningún plan trae la merma, dice sólo «No se incluye en los planes» (`textoDePlan`). */
    fun conPlan(plantilla: String, plan: String): String = textoDePlan(plan) { plantilla.replace("{plan}", it) }

    const val TITULO = "Registrar merma"
    const val SIN_PERMISO = "Pídele acceso a tu gerente"
    // `{plan}` = el plan que trae la merma (INVENTORY_TRACKING), con el nombre que manda el servidor: ver [conPlan].
    const val INCLUIDO_EN_PLAN = "Incluido en el Plan {plan}"

    const val BUSCAR = "Busca por nombre o SKU"
    const val ARTICULO = "Producto o insumo"
    const val CAMBIAR = "Cambiar"
    const val CANTIDAD = "Cantidad"
    const val MOTIVO = "Motivo"
    const val NOTA = "Nota"
    const val NOTA_OPCIONAL = "Agrega una nota (opcional)"
    const val NOTA_OBLIGATORIA = "Escribe qué pasó (obligatoria con «Otro»)"
    const val REGISTRAR = "Registrar"
    const val SIN_RESULTADOS = "No encontramos ese producto o insumo."

    const val NO_REGISTRABLES = "Estos productos no aparecen en la lista de merma:"
    // Lo ya vendido salió del inventario al venderse: mermarlo lo descontaría dos veces (Testarudo, 30-oct).
    private const val SI_YA_SE_VENDIO = "Si ya se vendió y lo rehicieron, no es merma: cobra el nuevo como «Cortesía»."
    const val MOTIVO_SIN_INVENTARIO =
        "No lleva inventario. Si lo preparan aquí, registra la merma de sus ingredientes. Si lo compran hecho, pide al dueño o gerente que en el dashboard abra el producto › «Configurar Inventario» › «Rastrear Inventario» › «Seguimiento de Cantidad». $SI_YA_SE_VENDIO"
    const val MOTIVO_CON_INVENTARIO =
        "Se descuenta por receta o su inventario está incompleto. Registra la merma de sus ingredientes, o pide al dueño o gerente que revise su inventario en el dashboard («Configurar Inventario»). $SI_YA_SE_VENDIO"

    fun motivoNoRegistrable(m: MotivoNoRegistrable): String = when (m) {
        MotivoNoRegistrable.SIN_INVENTARIO -> MOTIVO_SIN_INVENTARIO
        MotivoNoRegistrable.CON_INVENTARIO -> MOTIVO_CON_INVENTARIO
    }
    const val SIN_CATALOGO = "Sin catálogo guardado. Conéctate a internet para descargarlo."
    const val SIN_RED = "Sin conexión: la merma se guarda en este aparato y se sube sola."
    const val SIN_SESION = "Inicia sesión para registrar mermas."
    const val NO_SE_GUARDO = "No se pudo guardar la merma. Vuelve a intentarlo."

    /** Permisos 4e-4 (hz:1c2e2347:D7): lo que dice el teclado del PIN del gerente al abrir el formulario. */
    const val PIN_AL_ABRIR = "Registrar una merma"

    const val AVISO_DE_PLAN =
        "Registrar merma está incluido en el Plan {plan}. Lo que registres se guarda y se sube cuando tu negocio lo active."
    const val ACTUALIZAR = "Actualizar"

    const val CONFIRMAR_TITULO = "¿Registrar merma?"
    const val CONFIRMACION = "Vas a registrar {cantidad} de {articulo} como merma."
    const val CONFIRMAR = "Confirmar"

    const val REGISTRADA = "¡Merma registrada!"
    const val GUARDADA = "Merma guardada"
    const val SE_SUBIRA_SIN_RED = "Se subirá al recuperar la conexión."
    const val SE_SUBIRA_SIN_PLAN = "Se subirá cuando tu negocio active el Plan {plan}."

    const val HACE_MINUTOS = "Catálogo de hace {n} min"
    const val HACE_HORAS = "Catálogo de hace {n} h"
    const val HACE_DIAS = "Catálogo de hace {n} días"

    const val POR_SUBIR_TITULO = "Mermas por subir"
    const val POR_SUBIR_CONTADOR = "{n} por subir"
    const val SIN_PENDIENTES = "No hay mermas por subir."
    const val EN_ESPERA = "Espera su turno para subir."
    const val SE_REINTENTARA = "No se pudo subir todavía; se reintentará sola."
    /** hz:45c542ef:D4: la merma sólo sube con la sesión de quien la capturó, y esa persona ya no la tiene en este aparato. */
    const val ESPERA_A_QUIEN_LA_CAPTURO =
        "Se sube cuando quien la capturó vuelva a entrar en este aparato. Si ya no puede, descártala y regístrala de nuevo."
    const val SUBIENDO = "Se está subiendo."
    const val NO_SE_PUDO_REGISTRAR = "No se pudo registrar {articulos}: revísala en «Mermas por subir»."
    const val NO_SE_PUDIERON_REGISTRAR = "No se pudieron registrar {articulos}: revísalas en «Mermas por subir»."
    const val ENTENDIDO = "Entendido"
    const val ESTADO_DESCARTADA = "Descartada."
    const val ESTADO_APLICADA = "Sí se había registrado."
    const val CAPTURADA_POR_OTRA = "La capturó otra persona."
    const val REVISION_UNIDAD = "Su unidad cambió. Descártala y captúrala de nuevo."
    const val REVISION_ARTICULO = "Ese producto o insumo ya no existe. Descártala."
    const val REVISION_FOLIO = "El servidor ya tiene otra merma con este folio. Descártala y captúrala de nuevo."
    const val REVISION_CANTIDAD = "La cantidad es demasiado grande. Descártala y captúrala de nuevo."
    const val REVISION_PERMISO = "Ya no tienes permiso para registrar mermas. Pídeselo a tu gerente."
    const val REVISION_AUTORIZACION = "La autorización del gerente ya no sirve. Descártala y regístrala de nuevo con su PIN."
    const val REVISION_OTRA = "El servidor no la aceptó. Descártala y captúrala de nuevo."

    const val DESCARTAR = "Descartar"
    const val DESCARTAR_TITULO = "¿Descartar esta merma?"
    const val DESCARTAR_CONFIRMACION = "{cantidad} de {articulo} no se registrará. Si ya se había registrado, te lo diremos."
    const val DESCARTADA = "Merma descartada"
    const val YA_APLICADA = "Esta merma sí se había registrado. No la vuelvas a capturar."
    const val DESCARTAR_SIN_RED = "Necesitas conexión para descartar una merma."
    const val DESCARTAR_EN_CAMINO = "Esta merma se está subiendo. Espera un momento."
    const val DESCARTAR_SIN_PERMISO = "No tienes permiso para descartar mermas. Pídeselo a tu gerente."
    const val DESCARTAR_FALLO = "No se pudo descartar. Intenta de nuevo."

    const val HISTORIAL = "Ver historial"
    const val HISTORIAL_TITULO = "Historial de mermas"
    const val MIS_MERMAS = "Mis mermas"
    const val MERMAS_DEL_NEGOCIO = "Mermas del negocio"
    const val SIN_HISTORIAL = "Todavía no hay mermas registradas."
    const val HISTORIAL_SIN_RED =
        "Sin conexión. El historial necesita internet; lo que registraste sin red está en «Mermas por subir»."
    const val HISTORIAL_SIN_PLAN = "El historial de mermas está incluido en el Plan {plan}."
    const val HISTORIAL_FALLO = "No se pudo cargar el historial. Intenta de nuevo."
    const val REINTENTAR = "Reintentar"
    const val CARGAR_MAS = "Cargar más"
    const val HISTORIAL_CAMBIO = "La lista cambió mientras la leías."
    const val MOSTRANDO = "{n} de {total}"
    const val REGISTRO_DE = "Registró: {nombre}"
    const val SIN_EXISTENCIA = "{cantidad} sin existencia"

    const val ULTIMA_MERMA = "Última merma: {cantidad} de {articulo}"
    const val IMPRIMIR_COMPROBANTE = "Imprimir comprobante"
    const val COMPROBANTE_IMPRESO = "Comprobante enviado a la impresora"
    const val COMPROBANTE_NO_REGISTRADA = "Esta merma no se registró: revísala en «Mermas por subir»."
    const val SIN_IMPRESORA = "No hay impresora configurada. Agrégala en Más › Impresoras y cajón."
    const val SIN_PAPEL = "La impresora no tiene papel. Cambia el rollo y vuelve a imprimir."
    const val NO_SE_PUDO_IMPRIMIR = "No se pudo imprimir: {motivo}"

    /** La unidad del catálogo (el enum del servidor) → lo que lee el cajero. */
    val UNIDADES: Map<String, String> = mapOf(
        "KILOGRAM" to "kg",
        "GRAM" to "g",
        "MILLIGRAM" to "mg",
        "POUND" to "lb",
        "OUNCE" to "oz",
        "LITER" to "L",
        "MILLILITER" to "ml",
        "FLUID_OUNCE" to "fl oz",
        "CUP" to "taza",
        "TABLESPOON" to "cda",
        "TEASPOON" to "cdta",
        "UNIT" to "pza",
        "PIECE" to "pza",
        "DOZEN" to "doc",
        "BOX" to "caja",
        "BOTTLE" to "bot",
        "BAG" to "bolsa",
        "CAN" to "lata",
        "CASE" to "caja",
        "JAR" to "frasco",
        "TON" to "ton",
        "GALLON" to "gal",
        "QUART" to "cuarto",
        "PINT" to "pinta",
        "METER" to "m",
        "CENTIMETER" to "cm",
        "MILLIMETER" to "mm",
        "INCH" to "pulg",
        "FOOT" to "pie",
        "CELSIUS" to "°C",
        "FAHRENHEIT" to "°F",
        "MINUTE" to "min",
        "HOUR" to "h",
        "DAY" to "día",
    )
}
