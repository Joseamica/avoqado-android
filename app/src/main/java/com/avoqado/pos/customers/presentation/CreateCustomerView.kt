package com.avoqado.pos.customers.presentation

import android.app.Activity
import android.content.Intent
import android.provider.ContactsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.customers.domain.telefonoValido
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet
import com.avoqado.pos.designsystem.components.CloseButton
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.SobranteQueNoLlegaALaHoja
import com.avoqado.pos.designsystem.theme.AvoqadoAdaptiveSizeClass
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.transactions.presentation.exchange.TextosCambio

/**
 * ¿Se puede guardar el alta? Con [requirePhone] (el saldo a favor se usa con el teléfono, spec §4) pide nombre Y un teléfono de 10 a 15 dígitos (la misma regla de «Guardar teléfono»);
 * sin él, el teléfono o el correo: el SERVIDOR no guarda a nadie sin uno de los dos (hz:95925cb6:D3).
 */
internal fun puedeGuardarCliente(firstName: String, lastName: String, phone: String, email: String, requirePhone: Boolean): Boolean =
    if (requirePhone) (firstName.isNotBlank() || lastName.isNotBlank()) && telefonoValido(phone)
    else phone.isNotBlank() || email.isNotBlank()

/** W-1 (A5): con teléfono obligatorio, lo tecleado que todavía no alcanza se marca (la ayuda «10 a 15 dígitos» dice por qué). */
internal fun telefonoIncompleto(phone: String, requirePhone: Boolean): Boolean =
    requirePhone && phone.isNotBlank() && !telefonoValido(phone)

/**
 * Lo tecleado en «Crear cliente». Si lo guarda quien abre el formulario (el VM de Clientes) sobrevive también al giro que CAMBIA de
 * rama tablet/teléfono: ahí Compose tira lo guardado por posición (hz:95925cb6:D10). Sin él, el formulario lo guarda como siempre.
 */
class BorradorDeCliente {
    var firstName by mutableStateOf("")
    var lastName by mutableStateOf("")
    var phone by mutableStateOf("")
    var email by mutableStateOf("")
    /** Lo traído de la búsqueda siembra el formulario sólo la primera vez. */
    var sembrado by mutableStateOf(false)

    fun limpiar() { firstName = ""; lastName = ""; phone = ""; email = ""; sembrado = false }

    companion object {
        val Guardable = listSaver<BorradorDeCliente, Any>(
            save = { listOf(it.firstName, it.lastName, it.phone, it.email, it.sembrado) },
            restore = { v -> BorradorDeCliente().also { it.firstName = v[0] as String; it.lastName = v[1] as String; it.phone = v[2] as String; it.email = v[3] as String; it.sembrado = v[4] as Boolean } },
        )
    }
}

/**
 * La hoja del selector de clientes y de «Crear cliente» en una venta ya cobrada (detalle, reembolso y cambio). Mientras el
 * alta guarda no se descarta: el cliente se creaba y no quedaba en la venta (hz:94a235df:D11).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HojaDeClientes(onCerrar: () -> Unit, content: @Composable BoxScope.() -> Unit) {
    val guardando by PantallaDelPos.guardandoAlta.collectAsState()
    // Aquí y en `confirmValueChange` se lee el valor vivo: el estado de la hoja se queda con la primera lambda.
    val cerrar: () -> Unit = { if (!PantallaDelPos.guardandoAlta.value) onCerrar() }
    AvoqadoModalBottomSheet(
        onDismissRequest = cerrar,
        // Atrás (en Android 16 Material le gana al del formulario) y Esc no le preguntan a `confirmValueChange`.
        alAtras = cerrar,
        // Arrastrar y tocar fuera sí le preguntan.
        sheetState = rememberModalBottomSheetState(
            skipPartiallyExpanded = true,
            confirmValueChange = { it != SheetValue.Hidden || !PantallaDelPos.guardandoAlta.value },
        ),
        conXPropia = true,
        dragHandle = null,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        // La rueda del mouse baja la hoja sin «soltarla»: mientras guarda no le llega.
        Box(Modifier.fillMaxSize().then(if (guardando) Modifier.nestedScroll(SobranteQueNoLlegaALaHoja) else Modifier), content = content)
    }
}

@Composable
fun CreateCustomerView(
    viewModel: CustomersViewModel,
    initialPhone: String?,
    initialName: String?,
    onCustomerCreated: (Customer) -> Unit,
    onBack: () -> Unit,
    /**
     * El número del alta que pidió ESTE formulario, guardado por la pantalla con la misma persistencia que su bandera de formulario
     * abierto, y borrado al abrir otro (Codex apps r5; ver `CustomersViewModel.AltaTerminada`).
     */
    alta: Long?,
    onAlta: (Long?) -> Unit,
    requirePhone: Boolean = false,
    borrador: BorradorDeCliente? = null,
) {
    val context = LocalContext.current
    val isSaving by viewModel.isSaving.collectAsState()
    // Sólo el desenlace de SU alta, y en esta composición: tras girar, el formulario restaurado lo recibe y avisa a su pantalla.
    val terminada by viewModel.altaTerminada.collectAsState()
    val desenlace = desenlaceDelFormulario(terminada, alta)
    val alCrear by rememberUpdatedState(onCustomerCreated)
    LaunchedEffect(desenlace) {
        desenlace?.cliente?.let { onAlta(null); alCrear(it) }
    }
    // hz:a3cf9914:D28: el formulario se va (X, atrás, guardado, la hoja): suelta la autorización de su PIN y retira su teclado.
    DisposableEffect(Unit) { onDispose { viewModel.cerrarAlta() } }
    // Mientras guarda ESTE formulario no se sale, como «Crear producto» (hz:94a235df:D4): ni con la X, ni con «atrás» (se registra
    // después del de quien lo abre y gana), ni por las pestañas: la persona se crearía y no llegaría a la venta.
    val guardandoEsta = isSaving && alta != null
    BackHandler(enabled = guardandoEsta) {}
    DisposableEffect(guardandoEsta) {
        PantallaDelPos.guardandoAlta.value = guardandoEsta
        onDispose { PantallaDelPos.guardandoAlta.value = false }
    }

    // W-2 (A5): lo tecleado sobrevive a girar (el formulario restaurado no se ve vacío ni pierde lo escrito si el alta se rechaza).
    // Lo que se trajo de la búsqueda sólo siembra el formulario la primera vez.
    val nombreInicial = initialName.orEmpty().split(" ", limit = 2)
    val b = borrador ?: rememberSaveable(saver = BorradorDeCliente.Guardable) { BorradorDeCliente() }
    remember(b) {
        if (!b.sembrado) {
            b.firstName = nombreInicial.getOrElse(0) { "" }; b.lastName = nombreInicial.getOrElse(1) { "" }
            b.phone = initialPhone.orEmpty(); b.sembrado = true
        }
    }
    var firstName by b::firstName
    var lastName by b::lastName
    var phone by b::phone
    var email by b::email

    val contactPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.data?.let { contactUri ->
                val contentResolver = context.contentResolver
                contentResolver.query(contactUri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME)
                        if (nameIdx >= 0) {
                            val displayName = cursor.getString(nameIdx) ?: ""
                            val parts = displayName.split(" ", limit = 2)
                            if (parts.isNotEmpty()) firstName = parts[0]
                            if (parts.size >= 2) lastName = parts[1]
                        }

                        val idIdx = cursor.getColumnIndex(ContactsContract.Contacts._ID)
                        if (idIdx >= 0) {
                            val contactId = cursor.getString(idIdx)

                            contentResolver.query(
                                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                                null,
                                "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?",
                                arrayOf(contactId),
                                null,
                            )?.use { phoneCursor ->
                                if (phoneCursor.moveToFirst()) {
                                    val phoneIdx = phoneCursor.getColumnIndex(
                                        ContactsContract.CommonDataKinds.Phone.NUMBER,
                                    )
                                    if (phoneIdx >= 0) {
                                        phone = phoneCursor.getString(phoneIdx) ?: ""
                                    }
                                }
                            }

                            contentResolver.query(
                                ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                                null,
                                "${ContactsContract.CommonDataKinds.Email.CONTACT_ID} = ?",
                                arrayOf(contactId),
                                null,
                            )?.use { emailCursor ->
                                if (emailCursor.moveToFirst()) {
                                    val emailIdx = emailCursor.getColumnIndex(
                                        ContactsContract.CommonDataKinds.Email.ADDRESS,
                                    )
                                    if (emailIdx >= 0) {
                                        email = emailCursor.getString(emailIdx) ?: ""
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val canSave = puedeGuardarCliente(firstName, lastName, phone, email, requirePhone)

    val configuration = LocalConfiguration.current
    val adaptive = AvoqadoTheme.adaptive
    val lowDensityTabletFallback = configuration.densityDpi in 1..220 &&
        adaptive.sizeClass != AvoqadoAdaptiveSizeClass.Compact &&
        (!adaptive.isPortrait || configuration.screenWidthDp <= 900)
    val denseMode = adaptive.isAggressiveCompact || lowDensityTabletFallback
    val horizontalPadding = if (denseMode) AvoqadoTheme.spacing.lg else AvoqadoTheme.spacing.xl
    val verticalSpacing = if (denseMode) AvoqadoTheme.spacing.md else AvoqadoTheme.spacing.lg
    val actionSlotWidth = if (denseMode) 132.dp else 148.dp
    val headerActionContainer = MaterialTheme.colorScheme.onSurface
    val headerActionContent = MaterialTheme.colorScheme.surface

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.sm),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Crear cliente",
                textAlign = TextAlign.Center,
                fontWeight = FontWeight.SemiBold,
                style = if (denseMode) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CloseButton(onClick = onBack, enabled = !guardandoEsta)
                Spacer(modifier = Modifier.weight(1f))

                Box(
                    modifier = Modifier.width(actionSlotWidth),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    Button(
                        onClick = {
                            onAlta(viewModel.createCustomer(
                                firstName = firstName.ifBlank { null },
                                lastName = lastName.ifBlank { null },
                                phone = phone.ifBlank { null },
                                email = email.ifBlank { null },
                            ))
                        },
                        enabled = canSave && !isSaving,
                        shape = RoundedCornerShape(50),
                        contentPadding = PaddingValues(horizontal = AvoqadoTheme.spacing.lg),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = headerActionContainer,
                            contentColor = headerActionContent,
                            disabledContainerColor = headerActionContainer.copy(alpha = 0.35f),
                            disabledContentColor = headerActionContent.copy(alpha = 0.75f),
                        ),
                    ) {
                        if (isSaving) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = headerActionContent,
                            )
                            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.xs))
                        }

                        Text(
                            text = "Guardar",
                            style = if (denseMode) {
                                MaterialTheme.typography.titleSmall
                            } else {
                                MaterialTheme.typography.titleMedium
                            },
                        )
                    }
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = horizontalPadding),
        ) {
            Spacer(modifier = Modifier.height(if (denseMode) AvoqadoTheme.spacing.sm else AvoqadoTheme.spacing.md))

            // hz:a3cf9914:D28: cancelaron el teclado (o el PIN renovado no sirvió): gris, sin rojo, y «Guardar» lo vuelve a pedir.
            if (desenlace?.sinAutorizar == true) {
                Text(
                    "Se necesita autorización",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.sm),
                )
            }

            Button(
                onClick = {
                    val intent = Intent(Intent.ACTION_PICK, ContactsContract.Contacts.CONTENT_URI)
                    contactPickerLauncher.launch(intent)
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
            ) {
                Text(
                    text = "Importar desde Contactos",
                    style = if (denseMode) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.xs),
                )
            }

            Spacer(modifier = Modifier.height(verticalSpacing))

            Row(modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = firstName,
                    onValueChange = { firstName = it },
                    label = { Text("Nombre") },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                )
                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
                OutlinedTextField(
                    value = lastName,
                    onValueChange = { lastName = it },
                    label = { Text("Apellido") },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                )
            }

            Spacer(modifier = Modifier.height(verticalSpacing))

            OutlinedTextField(
                value = phone,
                onValueChange = { phone = it },
                // W-1 (A5): con teléfono obligatorio (saldo a favor) se marca y se dice qué pide, para que «Guardar» en gris se entienda.
                label = { Text(if (requirePhone) "Teléfono *" else "Teléfono") },
                supportingText = { Text(if (requirePhone) TextosCambio.TELEFONO_DIGITOS else "Escribe el teléfono o el correo") },
                isError = telefonoIncompleto(phone, requirePhone),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
            )

            Spacer(modifier = Modifier.height(verticalSpacing))

            OutlinedTextField(
                value = email,
                onValueChange = { email = it },
                label = { Text("Correo electrónico") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl))
        }
    }

    desenlace?.error?.let { motivo ->
        AvoqadoDialog(
            title = if (desenlace.enDuda) "No se pudo confirmar" else "No se pudo crear el cliente",
            onDismiss = { onAlta(null) },
            actionButton = {
                PrimaryButton(
                    text = "Entendido",
                    onClick = { onAlta(null) },
                    fullWidth = true,
                )
            },
        ) {
            Text(
                text = motivo,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * ¿Este desenlace es del formulario abierto? Sólo si lleva el número que su pantalla guardó para ESE formulario (Codex apps r5).
 * Lo demás (un alta de un formulario cerrado, perdido al girar o reemplazado) no llega a nadie.
 */
internal fun desenlaceDelFormulario(
    terminada: CustomersViewModel.AltaTerminada?,
    alta: Long?,
): CustomersViewModel.AltaTerminada? = terminada?.takeIf { alta != null && it.numero == alta }
