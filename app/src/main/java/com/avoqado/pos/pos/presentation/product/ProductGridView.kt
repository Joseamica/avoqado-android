package com.avoqado.pos.pos.presentation.product

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.avoqado.pos.articles.data.model.ArticleSection
import com.avoqado.pos.articles.presentation.textosDeCatalogoSinCargar
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.customers.presentation.CustomerCreditsViewModel
import com.avoqado.pos.designsystem.components.AvisoDeLecturaFallida
import com.avoqado.pos.designsystem.components.AvoqadoBrandLoader
import com.avoqado.pos.designsystem.components.CircleBackButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import com.avoqado.pos.pos.presentation.checkout.CheckoutLayoutPrefs
import com.avoqado.pos.pos.presentation.checkout.TileSize
import com.avoqado.pos.pos.presentation.product.variantes.EntradaDeCatalogo
import com.avoqado.pos.pos.presentation.product.variantes.Familia
import com.avoqado.pos.pos.presentation.product.variantes.HojaDeLaFamiliaAbierta
import com.avoqado.pos.pos.presentation.product.variantes.TileDeFamilia
import com.avoqado.pos.pos.presentation.product.variantes.agruparCatalogo

/**
 * Product grid with categories-first navigation matching iOS.
 * Shows category tiles first, then drills into products when a category is tapped.
 * Uncategorized products are shown alongside category tiles.
 */
@Composable
fun ProductGridView(
    viewModel: CartViewModel,
    /** hz:2eb4740a:D14: el descuento automático según DE QUIÉN es la venta. Sin default: [viewModel] es sólo el catálogo, y no sabe de la mesa. */
    automaticoDe: (Product) -> AutomaticoDelRenglon?,
    /** El grupo del cliente de esa venta. */
    grupoId: String?,
    /** Con el descuento automático de este momento o, si salió de la hoja de tallas, el que enseñó su botón (hz:3d4be3d8:D3). */
    onProductTap: (Product, AutomaticoDelRenglon?) -> Unit,
    onPackTap: ((com.avoqado.pos.articles.data.model.CreditPack) -> Unit)? = null,
    /** Menús por horario: cuando viene, la cuadrícula solo muestra las categorías
     *  (y sus productos) del menú activo. Null = catálogo completo, como siempre. */
    menuCategoryIds: Set<String>? = null,
    /** «Menú del aparato»: cuando viene, la cuadrícula ofrece la tarjeta «Todo ▸» (null = no la ofrece, como Mesas hoy). */
    onVerTodo: (() -> Unit)? = null,
    /** El lector de la pistola para la hoja de tallas (otra ventana); sólo el cobro lo pasa (D6). */
    teclasDeLaHoja: ((android.view.KeyEvent) -> Boolean)? = null,
    /** Qué tan densa se ve la cuadrícula EN ESTE APARATO. El default lee la
     *  preferencia local, así que las pantallas que no la manejan (mesas) la
     *  respetan sin tener que enterarse. El mostrador la pasa explícita para
     *  que el cambio se vea sin salir de la pantalla. */
    tileSize: TileSize = CheckoutLayoutPrefs.tileSize(androidx.compose.ui.platform.LocalContext.current),
) {
    // Agotado AVISA, nunca bloquea (Square-parity 2026-08-12): el tap agrega
    // siempre — el registro puede estar desfasado y el producto sí existir en
    // el anaquel. El aviso lo emite el ViewModel al agregar; el chip del tile
    // conserva la etiqueta. (Antes el tap abría un modal que mataba la venta.)
    val tapOrInfo: (Product) -> Unit = { p -> onProductTap(p, automaticoDe(p)) }

    val allProductsUnfiltered by viewModel.enVenta.collectAsState()
    val categoriesUnfiltered by viewModel.categories.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    // Variantes: la familia ocupa el lugar de su primera variante; sin familias, la cuadrícula de hoy (mismas llaves y orden).
    val familias by viewModel.familias.collectAsState()
    // La hoja abierta guarda sólo el groupId y lee la familia VIGENTE (Codex 7).
    var abierta by remember { mutableStateOf<String?>(null) }
    var cierresAlAbrir by remember { mutableIntStateOf(0) }   // D6: los cierres que ya había al tocarla

    // Prepaid credit packs (membresías), shown as tiles when onPackTap is set.
    val creditsVM: CustomerCreditsViewModel =
        androidx.hilt.navigation.compose.hiltViewModel()
    val packs by creditsVM.packs.collectAsState()
    // D15: el ⟳ también vuelve a pedir los paquetes (uno apagado en el panel ya no se queda en la cuadrícula).
    val recargasDelCatalogo by viewModel.recargasDelCatalogo.collectAsState()
    androidx.compose.runtime.LaunchedEffect(onPackTap != null, recargasDelCatalogo) {
        if (onPackTap != null) creditsVM.loadPacks()
    }
    // hz:15ec4b14:D8: si la app se abrió sin internet, los paquetes no se leyeron; se piden otra vez al volver la red.
    val listaDePaquetes by creditsVM.lista.collectAsState()
    val enLinea by viewModel.conexionDelAtajo.collectAsState()
    androidx.compose.runtime.LaunchedEffect(enLinea) {
        if (onPackTap != null && enLinea && creditsVM.lista.value == CustomerCreditsViewModel.Lista.FALLO) creditsVM.loadPacks()
    }
    val faltanPaquetes = onPackTap != null && packs.isEmpty()

    CuadriculaDeProductos(
        allProductsUnfiltered = allProductsUnfiltered, categoriesUnfiltered = categoriesUnfiltered,
        isLoading = isLoading || faltanPaquetes && listaDePaquetes == CustomerCreditsViewModel.Lista.CARGANDO,
        sinCargar = if (faltanPaquetes && listaDePaquetes == CustomerCreditsViewModel.Lista.FALLO) (if (enLinea) FalloDeLectura.SERVIDOR else FalloDeLectura.SIN_RED) else null,
        onReintentar = viewModel::refreshProducts,
        familias = familias, packs = if (onPackTap != null) packs else emptyList(), onPackTap = onPackTap,
        menuCategoryIds = menuCategoryIds, onVerTodo = onVerTodo, tileSize = tileSize,
        onProductTap = tapOrInfo, onFamiliaTap = { cierresAlAbrir = viewModel.cierresDeHojas.value; abierta = it.groupId },
    )

    // La variante elegida sigue el MISMO camino que tocar un producto suelto en esta pantalla (R1).
    HojaDeLaFamiliaAbierta(viewModel, automaticoDe, grupoId, abierta, onCerrar = { abierta = null }, onElegir = onProductTap, teclasDeLaHoja = teclasDeLaHoja, cierresAlAbrir = cierresAlAbrir)
}

/** La cuadrícula sin ViewModel (la pinta `ProductGridView` y la prueba de escritorio de «Menú del aparato»). */
@Composable
internal fun CuadriculaDeProductos(
    allProductsUnfiltered: List<Product>,
    categoriesUnfiltered: List<ProductCategory>,
    isLoading: Boolean,
    familias: Map<String, Familia>,
    packs: List<com.avoqado.pos.articles.data.model.CreditPack>,
    onPackTap: ((com.avoqado.pos.articles.data.model.CreditPack) -> Unit)?,
    menuCategoryIds: Set<String>?,
    onVerTodo: (() -> Unit)?,
    tileSize: TileSize,
    onProductTap: (Product) -> Unit,
    onFamiliaTap: (Familia) -> Unit,
    /** Los paquetes no se pudieron leer: sin nada más que enseñar se dice eso, no «No hay productos». */
    sinCargar: FalloDeLectura? = null,
    onReintentar: () -> Unit = {},
) {
    val tapOrInfo = onProductTap
    val allProducts = remember(allProductsUnfiltered, menuCategoryIds) {
        if (menuCategoryIds == null) allProductsUnfiltered
        else allProductsUnfiltered.filter { it.categoryId != null && it.categoryId in menuCategoryIds }
    }
    val categories = remember(categoriesUnfiltered, menuCategoryIds) {
        if (menuCategoryIds == null) categoriesUnfiltered
        else categoriesUnfiltered.filter { it.id in menuCategoryIds }
    }

    var selectedCategory by remember { mutableStateOf<ProductCategory?>(null) }

    // Reset category when products clear (venue switch)
    val isEmpty = allProducts.isEmpty()
    androidx.compose.runtime.LaunchedEffect(isEmpty) {
        if (isEmpty && selectedCategory != null) {
            selectedCategory = null
        }
    }
    // «Menú del aparato»: si el filtro cambia y la categoría abierta ya no se ve, regresa a la raíz.
    androidx.compose.runtime.LaunchedEffect(menuCategoryIds, selectedCategory?.id) {
        if (!MenuDelAparato.categoriaAbiertaSigue(selectedCategory?.id, menuCategoryIds)) selectedCategory = null
    }
    // «Atrás» hace lo que la flecha de la categoría (hz:94a235df:D5). Lo que se abra encima se registra después y gana.
    BackHandler(enabled = selectedCategory != null) { selectedCategory = null }

    Column(modifier = Modifier.fillMaxSize()) {
        // Breadcrumb navigation (only when viewing a category)
        if (selectedCategory != null) {
            BreadcrumbNavigation(
                categoryName = selectedCategory?.name ?: "",
                onBack = { selectedCategory = null },
            )
        }

        // Content
        when {
            isLoading && allProducts.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        AvoqadoBrandLoader(size = 72.dp)
                        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
                        Text(
                            text = "Cargando productos...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            selectedCategory == null -> {
                // Categories + uncategorized products grid
                val uncategorized = remember(allProducts) { allProducts.filter { it.categoryId == null && it.category == null } }
                val sueltos = remember(uncategorized, familias) { agruparCatalogo(uncategorized, familias) }

                if (categories.isEmpty() && uncategorized.isEmpty() && packs.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            if (sinCargar != null) AvisoDeLecturaFallida(sinCargar, textosDeCatalogoSinCargar(ArticleSection.PRODUCTS, sinCargar), onReintentar)
                            else Text(
                                text = "No hay productos",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (onVerTodo != null) {
                                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                                Box(modifier = Modifier.width(160.dp)) { TarjetaVerTodo(onVerTodo, tileSize) }
                            }
                        }
                    }
                } else {
                    CategoriesGrid(
                        categories = categories,
                        uncategorized = sueltos,
                        onCategoryTap = { selectedCategory = it },
                        onProductTap = tapOrInfo,
                        onFamiliaTap = onFamiliaTap,
                        packs = packs,
                        onPackTap = onPackTap,
                        onVerTodo = onVerTodo,
                        tileSize = tileSize,
                    )
                }
            }
            else -> {
                // Products in selected category
                val categoryProducts = remember(allProducts, selectedCategory) {
                    allProducts.filter { it.categoryId == selectedCategory?.id || it.category?.id == selectedCategory?.id }
                }

                if (categoryProducts.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(top = 60.dp),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = "No hay productos en esta categoría",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    ProductsGrid(
                        entradas = remember(categoryProducts, familias) { agruparCatalogo(categoryProducts, familias) },
                        onProductTap = tapOrInfo,
                        onFamiliaTap = onFamiliaTap,
                        tileSize = tileSize,
                    )
                }
            }
        }
    }

}

// MARK: - Breadcrumb Navigation

@Composable
private fun BreadcrumbNavigation(
    categoryName: String,
    onBack: () -> Unit,
) {
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Back button
            CircleBackButton(onClick = onBack)

            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))

            // "Todos los productos" (clickable, gray text)
            Text(
                text = "Todos los productos",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.clickable(onClick = onBack),
            )

            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))

            // Chevron
            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))

            // Category name (bold, underlined)
            Text(
                text = categoryName,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontWeight = FontWeight.SemiBold,
                    textDecoration = TextDecoration.Underline,
                ),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }

        HorizontalDivider()
    }
}

// MARK: - Categories Grid

@Composable
private fun CategoriesGrid(
    categories: List<ProductCategory>,
    uncategorized: List<EntradaDeCatalogo>,
    onCategoryTap: (ProductCategory) -> Unit,
    onProductTap: (Product) -> Unit,
    onFamiliaTap: (Familia) -> Unit,
    packs: List<com.avoqado.pos.articles.data.model.CreditPack> = emptyList(),
    onPackTap: ((com.avoqado.pos.articles.data.model.CreditPack) -> Unit)? = null,
    onVerTodo: (() -> Unit)? = null,
    tileSize: TileSize,
) {
    LazyVerticalGrid(
        // Adaptive y no Fixed(3): el mismo código corre en un panel de 640 dp y
        // en un teléfono de 400. Con Fixed(3) el teléfono heredaba las columnas
        // de la tablet y los tiles salían enormes en los dos.
        columns = GridCells.Adaptive(tileSize.minTileWidthDp.dp),
        contentPadding = PaddingValues(AvoqadoTheme.spacing.lg),
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
    ) {
        // Category tiles first
        items(categories, key = { "cat_${it.id}" }) { category ->
            CategoryTile(
                category = category,
                onClick = { onCategoryTap(category) },
                tileSize = tileSize,
            )
        }

        // «Menú del aparato»: salir del filtro del aparato, después de las categorías
        if (onVerTodo != null) {
            item(key = "ver_todo") { TarjetaVerTodo(onVerTodo, tileSize) }
        }

        // Uncategorized products after categories (las llaves de hoy: `prod_<id>`)
        items(uncategorized, key = { llaveDe(it, prefijo = "prod_") }) { entrada ->
            TileDeEntrada(entrada, onProductTap, onFamiliaTap, tileSize)
        }

        // Prepaid credit packs (membresías) — sellable straight from the grid
        if (onPackTap != null) {
            items(packs, key = { "pack_${it.id}" }) { pack ->
                CreditPackTile(pack = pack, onClick = { onPackTap(pack) }, tileSize = tileSize)
            }
        }
    }
}

// MARK: - Products Grid

@Composable
internal fun ProductsGrid(
    entradas: List<EntradaDeCatalogo>,
    onProductTap: (Product) -> Unit,
    onFamiliaTap: (Familia) -> Unit,
    tileSize: TileSize,
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(tileSize.minTileWidthDp.dp),
        contentPadding = PaddingValues(AvoqadoTheme.spacing.lg),
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
    ) {
        // Dentro de una categoría la llave de hoy es el id pelón (Codex 8).
        items(entradas, key = { llaveDe(it, prefijo = "") }) { entrada ->
            TileDeEntrada(entrada, onProductTap, onFamiliaTap, tileSize)
        }
    }
}

/** La llave de HOY para un producto suelto (`prefijo` + id) y `fam_<groupId>` para una familia. */
private fun llaveDe(entrada: EntradaDeCatalogo, prefijo: String): String = when (entrada) {
    is EntradaDeCatalogo.Suelto -> prefijo + entrada.producto.id
    is EntradaDeCatalogo.DeFamilia -> "fam_${entrada.familia.groupId}"
}

@Composable
private fun TileDeEntrada(
    entrada: EntradaDeCatalogo,
    onProductTap: (Product) -> Unit,
    onFamiliaTap: (Familia) -> Unit,
    tileSize: TileSize,
) {
    when (entrada) {
        is EntradaDeCatalogo.Suelto -> ProductTile(
            product = entrada.producto,
            onClick = { onProductTap(entrada.producto) },
            tileSize = tileSize,
        )
        is EntradaDeCatalogo.DeFamilia -> TileDeFamilia(entrada.familia, tileSize, onTap = { onFamiliaTap(entrada.familia) })
    }
}

// MARK: - Category Tile

@Composable
private fun CreditPackTile(
    pack: com.avoqado.pos.articles.data.model.CreditPack,
    onClick: () -> Unit,
    tileSize: TileSize,
) {
    val bg = MaterialTheme.colorScheme.primary
    val fg = MaterialTheme.colorScheme.onPrimary
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(tileSize.categoryAspect)
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
            .background(bg)
            .clickable(onClick = onClick),
    ) {
        if (tileSize.mostrarIcono) {
            Icon(
                imageVector = Icons.Default.Star,
                contentDescription = null,
                modifier = Modifier
                    .padding(tileSize.paddingDp.dp)
                    .size(tileSize.iconoDp.dp)
                    .align(Alignment.TopStart),
                tint = fg.copy(alpha = 0.9f),
            )
        }
        Column(
            modifier = Modifier
                .align(if (tileSize.mostrarIcono) Alignment.BottomStart else Alignment.CenterStart)
                .padding(tileSize.paddingDp.dp),
        ) {
            Text(
                text = pack.name,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = fg,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${pack.creditsLabel} · ${pack.displayPrice}",
                style = MaterialTheme.typography.labelSmall,
                color = fg.copy(alpha = 0.85f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** «Todo ▸»: mismo estilo que `CategoryTile`, en gris para que no parezca una categoría más. */
@Composable
private fun TarjetaVerTodo(onClick: () -> Unit, tileSize: TileSize) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(tileSize.categoryAspect)
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick),
    ) {
        Text(
            text = TextosMenuDelAparato.TODO,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.CenterStart).padding(tileSize.paddingDp.dp),
        )
    }
}

@Composable
private fun CategoryTile(
    category: ProductCategory,
    onClick: () -> Unit,
    tileSize: TileSize,
) {
    // El color del negocio sólo si es válido; la letra encima se elige por lo claro del fondo (blanco sobre amarillo
    // no se lee — «Postres», iOS 30-oct; espejo de `Color.letraSobre(hex:)` en iOS).
    val colorDelNegocio = category.color?.takeIf { it.isNotEmpty() }?.let { hex -> parseHexColor(hex)?.let { hex } }
    val bgColor = colorDelNegocio?.let { parseHexColor(it) } ?: MaterialTheme.colorScheme.primary
    val contentColor = colorDelNegocio?.let { letraSobreColorDelNegocio(it, MaterialTheme.colorScheme.onSurface) }
        ?: MaterialTheme.colorScheme.onPrimary

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(tileSize.categoryAspect)
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
            .background(bgColor)
            .clickable(onClick = onClick),
    ) {
        // Grid icon top-left. En compacto no cabe junto al nombre: gana el
        // nombre, que es lo que el cajero lee para decidir.
        if (tileSize.mostrarIcono) {
            Icon(
                imageVector = Icons.Default.GridView,
                contentDescription = null,
                modifier = Modifier
                    .padding(tileSize.paddingDp.dp)
                    .size(tileSize.iconoDp.dp)
                    .align(Alignment.TopStart),
                tint = contentColor.copy(alpha = 0.8f),
            )
        }

        Text(
            text = category.name,
            style = MaterialTheme.typography.labelLarge,
            color = contentColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(if (tileSize.mostrarIcono) Alignment.BottomStart else Alignment.CenterStart)
                .padding(tileSize.paddingDp.dp),
        )
    }
}

// MARK: - Product Tile

@Composable
private fun ProductTile(
    product: Product,
    onClick: () -> Unit,
    tileSize: TileSize,
) {
    val (bgColor, colorDeIniciales) = coloresDeTile(product.color)

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .shadow(
                elevation = 2.dp,
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
            ),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
        color = MaterialTheme.colorScheme.surface,
        onClick = onClick,
    ) {
        // Agotado ya NO se atenúa: el tile sigue vendible (Square-parity
        // 2026-08-12) y la etiqueta viaja en el chip de la esquina.
        Column {
            // Image container
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(tileSize.productImageAspect)
                    .background(bgColor)
                    .clip(RoundedCornerShape(
                        topStart = AvoqadoTheme.cornerRadius.md,
                        topEnd = AvoqadoTheme.cornerRadius.md,
                    )),
            ) {
                // D6 (2-nov): sin foto, mientras carga o si falla, el color y las iniciales (iOS igual). Antes una foto que no
                // cargaba dejaba la tarjeta gris y sin iniciales.
                FotoConRespaldo(
                    url = product.imageUrl,
                    contentDescription = product.name,
                    colorDelIndicador = colorDeIniciales,
                    modifier = Modifier.matchParentSize(),
                ) {
                    // Initials (2 letters, bottom-left, bold)
                    Text(
                        text = inicialesDeTile(product.name),
                        style = MaterialTheme.typography.headlineMedium.copy(
                            fontWeight = FontWeight.Bold,
                        ),
                        color = colorDeIniciales,
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(AvoqadoTheme.spacing.sm),
                    )
                }

                // «Agotado» y «tiene modificadores» comparten la esquina de arriba a la derecha: van en UNA fila para que
                // no se encimen (los dos alineados a TopEnd se pintaban uno sobre otro; visto en iOS el 30-oct, igual aquí).
                Row(
                    modifier = Modifier.align(Alignment.TopEnd),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (product.isOutOfStock) {
                        val existencia = product.availableQuantityExact ?: product.availableQuantity?.toDouble()
                        // Con peso: el ícono de modificadores se mide primero y nunca se queda sin lugar; el chip toma lo
                        // que sobra y se recorta con «…» (Codex r1 #2: una existencia larga lo dejaba en cero).
                        ChipDeAgotado(
                            texto = if (existencia != null && existencia < 0) "Agotado · ${formatChipQty(existencia)}" else "Agotado · 0",
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }

                    // Modifier indicator
                    if (product.hasModifiers) {
                        Icon(
                            imageVector = Icons.Default.Tune,
                            contentDescription = "Tiene modificadores",
                            tint = Color.White,
                            modifier = Modifier
                                .padding(AvoqadoTheme.spacing.xs)
                                .background(
                                    Color.Black.copy(alpha = 0.6f),
                                    RoundedCornerShape(AvoqadoTheme.cornerRadius.sm),
                                )
                                .padding(AvoqadoTheme.spacing.xs)
                                .size(14.dp),
                        )
                    }
                }

                // Variants badge (top-left)
                if (!product.variants.isNullOrEmpty() && product.variants.size > 1) {
                    InsigniaDeTile(texto = "${product.variants.size} variantes", modifier = Modifier.align(Alignment.TopStart))
                }
            }

            // Product info
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(AvoqadoTheme.spacing.sm),
            ) {
                Text(
                    text = product.name,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )

                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxs))

                Text(
                    text = product.displayPrice,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

// MARK: - Piezas del tile que comparte el botón de una familia (`TileDeFamilia`): mismo aspecto que `ProductTile`

/**
 * Fondo de la imagen y color de las iniciales: el color propio del producto si lo trae (con letra oscura si el color es
 * claro); si no, los del tema.
 */
@Composable
internal fun coloresDeTile(hexColor: String?): Pair<Color, Color> {
    val fondo = hexColor?.let { parseHexColor(it) }
    return Pair(
        fondo ?: MaterialTheme.colorScheme.surfaceVariant,
        if (fondo != null && hexColor != null) {
            letraSobreColorDelNegocio(hexColor, MaterialTheme.colorScheme.onSurface)
        } else {
            MaterialTheme.colorScheme.onSurface
        },
    )
}

/** Insignia de arriba a la izquierda («N variantes»): oscura sobre la foto o el color del tile, en cualquier tema. */
@Composable
internal fun InsigniaDeTile(texto: String, modifier: Modifier) {
    Text(
        text = texto,
        style = MaterialTheme.typography.labelSmall,
        color = Color.White,
        modifier = modifier
            .padding(AvoqadoTheme.spacing.sm)
            .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(AvoqadoTheme.cornerRadius.sm))
            .padding(horizontal = AvoqadoTheme.spacing.xs, vertical = AvoqadoTheme.spacing.xxs),
    )
}

/**
 * Chip «Agotado» de la esquina, no badge central: informa sin estorbar el tap — el producto SIGUE vendible y el stock quedará en
 * negativo como señal (mockup aprobado 2026-08-12).
 */
@Composable
internal fun ChipDeAgotado(texto: String, modifier: Modifier) {
    Text(
        text = texto,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        color = Color.White,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .padding(AvoqadoTheme.spacing.xs)
            .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(50))
            .padding(horizontal = AvoqadoTheme.spacing.sm, vertical = 2.dp),
    )
}

// MARK: - Helpers

private fun parseHexColor(hex: String): Color? {
    return try {
        val cleanHex = if (hex.startsWith("#")) hex else "#$hex"
        Color(android.graphics.Color.parseColor(cleanHex))
    } catch (_: Exception) {
        null
    }
}

/** "−2" · "−0.75": el chip del tile muestra el faltante sin decimales de sobra. */
private fun formatChipQty(value: Double): String {
    val abs = kotlin.math.abs(value)
    val texto = if (abs == abs.toLong().toDouble()) abs.toLong().toString() else String.format("%.2f", abs)
    return "−$texto"
}
