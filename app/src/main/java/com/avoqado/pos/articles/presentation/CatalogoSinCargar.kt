package com.avoqado.pos.articles.presentation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.model.ArticleSection
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.designsystem.components.AvisoDeLecturaFallida
import com.avoqado.pos.designsystem.components.TextosDeLecturaFallida

/** hz:00e03653:D16: una sección de Catálogo que no pudo cargar su lista. Se desplaza para que también sirva el gesto de jalar. */
@Composable
internal fun CatalogoSinCargar(seccion: ArticleSection, fallo: FalloDeLectura, onReintentar: () -> Unit) {
    Box(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        contentAlignment = Alignment.Center,
    ) {
        AvisoDeLecturaFallida(fallo = fallo, textos = textosDeCatalogoSinCargar(seccion, fallo), onReintentar = onReintentar)
    }
}

/** Dice que la lista no se pudo cargar, nunca que está vacía. PURA. */
internal fun textosDeCatalogoSinCargar(seccion: ArticleSection, fallo: FalloDeLectura): TextosDeLecturaFallida {
    val noCargaron = when (seccion) {
        ArticleSection.PRODUCTS -> "No se pudieron cargar los productos"
        ArticleSection.CATEGORIES -> "No se pudieron cargar las categorías"
        ArticleSection.MODIFIERS -> "No se pudieron cargar los modificadores"
        ArticleSection.DISCOUNTS -> "No se pudieron cargar los descuentos"
        ArticleSection.COUPONS -> "No se pudieron cargar los cupones"
        ArticleSection.CREDIT_PACKS -> "No se pudieron cargar los paquetes"
        ArticleSection.OPTIONS -> "No se pudieron cargar las opciones"
        ArticleSection.UNITS -> "No se pudo cargar la lista"
    }
    return when (fallo) {
        FalloDeLectura.SIN_RED -> TextosDeLecturaFallida("Sin conexión", "$noCargaron. Toca «Reintentar» cuando vuelva la conexión.")
        FalloDeLectura.SERVIDOR -> TextosDeLecturaFallida(noCargaron, "El servidor no respondió bien. Toca «Reintentar» en un momento.")
    }
}

/**
 * Lo mismo en una línea, para un selector dentro de una hoja (ahí no hay «Reintentar»). Si sí se leyó, es que no hay: donde sin
 * uno no se puede seguir, dice qué hacer, según si [puedeCrear] (hz:40b5938b:D3); una categoría no es obligatoria al crear (`null`). PURA.
 */
internal fun avisoDeSelectorVacio(
    seccion: ArticleSection,
    lectura: ArticlesRepository.Lectura?,
    puedeCrear: Boolean = true,
): String? = when (lectura) {
    ArticlesRepository.Lectura.Hecha -> when (seccion) {
        ArticleSection.DISCOUNTS -> "No hay descuentos"
        ArticleSection.PRODUCTS -> "No hay productos"
        else -> null
    }?.plus(if (puedeCrear) ": primero crea uno." else ". Pídele uno a quien administra el negocio.")
    null -> "Cargando…"
    is ArticlesRepository.Lectura.Fallida -> {
        val noCargaron = textosDeCatalogoSinCargar(seccion, FalloDeLectura.SERVIDOR).titulo
        if (lectura.fallo == FalloDeLectura.SIN_RED) "Sin conexión. $noCargaron." else "$noCargaron."
    }
}
