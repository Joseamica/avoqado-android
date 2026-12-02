package com.avoqado.pos.articles.presentation

import com.avoqado.pos.articles.data.model.ArticleSection

/**
 * hz:5fad4f26:D4 (1-dic-2026). Cada botón de «Artículos» y el permiso que el SERVIDOR le pide a esa llamada:
 * `mobile.routes.ts` para productos, categorías, descuentos, cupones y opciones; `dashboard.routes.ts` para
 * modificadores y paquetes de crédito.
 *
 * Antes la pantalla ofrecía «+», «Editar» y «Eliminar» a todo el que entraba y el 403 llegaba al confirmar. Ahora el
 * botón sale sólo si esa llamada va a pasar ([ArticlesViewModel.puede]), y la sección entera sale sólo si queda algún
 * botón que ofrecer ([seccionesVisibles]): «Artículos» es una pantalla de edición, no de consulta.
 *
 * Si el servidor cambia el permiso de una ruta, se cambia aquí: es la única copia en la app.
 */
enum class AccionDeArticulos(val permiso: String, val seccion: ArticleSection, private val queHace: String) {
    CREAR_PRODUCTO("tpv-products:write", ArticleSection.PRODUCTS, "crear artículos"),
    EDITAR_PRODUCTO("menu:update", ArticleSection.PRODUCTS, "editar artículos"),
    ELIMINAR_PRODUCTO("menu:delete", ArticleSection.PRODUCTS, "eliminar artículos"),

    CREAR_CATEGORIA("menu:create", ArticleSection.CATEGORIES, "crear categorías"),
    EDITAR_CATEGORIA("menu:update", ArticleSection.CATEGORIES, "editar categorías"),
    ELIMINAR_CATEGORIA("menu:delete", ArticleSection.CATEGORIES, "eliminar categorías"),

    /** Crear un grupo y también AGREGAR una opción a un grupo que ya existe (`POST …/modifiers`). */
    CREAR_MODIFICADORES("menu:create", ArticleSection.MODIFIERS, "agregar modificadores"),
    /** Editar el grupo, editar una opción y archivarla (la app «elimina» una opción con `PATCH active:false`). */
    EDITAR_MODIFICADORES("menu:update", ArticleSection.MODIFIERS, "editar modificadores"),
    ELIMINAR_MODIFICADORES("menu:delete", ArticleSection.MODIFIERS, "eliminar modificadores"),

    /** El servidor pide `menu:create` también para borrar una opción de producto (`mobile.routes.ts`). */
    CAMBIAR_OPCIONES("menu:create", ArticleSection.OPTIONS, "cambiar las opciones"),

    CREAR_DESCUENTO("discounts:create", ArticleSection.DISCOUNTS, "crear descuentos"),
    EDITAR_DESCUENTO("discounts:update", ArticleSection.DISCOUNTS, "editar descuentos"),
    ELIMINAR_DESCUENTO("discounts:delete", ArticleSection.DISCOUNTS, "eliminar descuentos"),

    CREAR_CUPON("coupons:create", ArticleSection.COUPONS, "crear cupones"),
    EDITAR_CUPON("coupons:update", ArticleSection.COUPONS, "editar cupones"),
    ELIMINAR_CUPON("coupons:delete", ArticleSection.COUPONS, "eliminar cupones"),

    CREAR_PAQUETE("creditPacks:create", ArticleSection.CREDIT_PACKS, "crear paquetes de crédito"),
    EDITAR_PAQUETE("creditPacks:update", ArticleSection.CREDIT_PACKS, "editar paquetes de crédito"),
    ELIMINAR_PAQUETE("creditPacks:delete", ArticleSection.CREDIT_PACKS, "eliminar paquetes de crédito"),
    ;

    /** Lo que se le dice a quien llega a la acción sin el permiso (una hoja que ya estaba abierta, un botón viejo). */
    val motivo: String get() = "Tu puesto no tiene permiso para $queHace. Pídeselo a quien administra el negocio."

    companion object {
        /**
         * Las secciones que se le enseñan a quien cumple [puede], en el orden de siempre. «Unidades» no llama al
         * servidor (son de la pantalla): acompaña a «Productos», que es donde se usan. PURA.
         */
        fun seccionesVisibles(puede: (AccionDeArticulos) -> Boolean): List<ArticleSection> {
            val conAlgoQueHacer = entries.filter(puede).map { it.seccion }.toSet()
            return ArticleSection.entries.filter { seccion ->
                when (seccion) {
                    // Próximamente: habilitar sección "Opciones" cuando esté lista para producción.
                    ArticleSection.OPTIONS -> false
                    ArticleSection.UNITS -> ArticleSection.PRODUCTS in conAlgoQueHacer
                    else -> seccion in conAlgoQueHacer
                }
            }
        }
    }
}
