package com.avoqado.pos.auth.presentation

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.foundation.Image
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.hilt.navigation.compose.hiltViewModel
import com.avoqado.pos.auth.data.model.VenueData
import com.avoqado.pos.auth.data.toStoredVenue
import com.avoqado.pos.customers.domain.sinAcentos
import com.avoqado.pos.designsystem.components.AuthButton
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.BackButton
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.SearchPillField
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Error

@Composable
fun SignInFlowScreen(
    onLoginSuccess: () -> Unit,
    onBack: () -> Unit,
    viewModel: SignInViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsState()
    val activity = LocalContext.current.findFragmentActivity()
    val keyboardController = LocalSoftwareKeyboardController.current

    // «Atrás» del sistema, igual que la flecha: sin esto la app se iba al fondo sin cortar la entrada, y a quien la abriera después le
    // salía la pregunta de la persona anterior.
    BackHandler { viewModel.atras(onBack) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .statusBarsPadding(),
    ) {
        // Custom back button (iOS-style circular)
        Row(
            modifier = Modifier
                .padding(horizontal = AvoqadoTheme.spacing.xl)
                .padding(top = AvoqadoTheme.spacing.md),
        ) {
            BackButton(onClick = { viewModel.atras(onBack) })
            Spacer(modifier = Modifier.weight(1f))
        }

        // hz:23ae0a89:D3: fuera del `verticalScroll` de abajo, porque la lista trae su propio desplazamiento (hay quien tiene 60 sucursales).
        if (uiState.step == SignInStep.SUCURSAL) {
            ElegirSucursal(
                sucursales = uiState.sucursales,
                entrandoA = uiState.entrandoA,
                aviso = uiState.errorMessage,
                onElegir = { viewModel.elegirSucursal(it, onLoginSuccess) },
            )
        }

        // Content
        //
        // D6 (2-nov): en la tableta Samsung SM-X133 en horizontal, el teclado dejaba «Iniciar sesión» debajo de lo visible:
        // sólo se entraba con «Realiz.» del teclado. Con `reverseScrolling`, cuando el contenido no cabe (teclado abierto)
        // queda anclado ABAJO: se ven el botón y, arriba de él, el campo; lo que se recorta es el título. Sin teclado todo
        // cabe y se ve igual que antes. El margen de arriba va DENTRO del scroll, para que no se coma 40 dp de lo poco que
        // deja el teclado.
        else Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 40.dp)
                .imePadding()
                .verticalScroll(rememberScrollState(), reverseScrolling = true)
                .padding(top = 40.dp),
        ) {
            AnimatedContent(
                targetState = uiState.step,
                label = "sign_in_step",
            ) { step ->
                when (step) {
                    SignInStep.EMAIL -> EmailStepContent(
                        email = uiState.email,
                        onEmailChange = viewModel::onEmailChange,
                        isEmailValid = uiState.isEmailValid,
                        isLoading = uiState.isLoading,
                        esperandoNavegador = uiState.esperandoNavegador,
                        errorMessage = uiState.errorMessage,
                        onGoogle = { activity?.let { viewModel.loginWithGoogle(it, onLoginSuccess) } },
                        onCancelarGoogle = viewModel::cancelarGoogle,
                        canUseBiometric = uiState.canUseBiometric,
                        biometricEmail = uiState.biometricEmail,
                        onNext = {
                            keyboardController?.hide()
                            viewModel.goToPassword()
                        },
                        onBiometricLogin = {
                            activity?.let { viewModel.loginWithBiometric(it, onLoginSuccess) }
                        },
                    )
                    SignInStep.PASSWORD -> PasswordStepContent(
                        email = uiState.email,
                        password = uiState.password,
                        onPasswordChange = viewModel::onPasswordChange,
                        isPasswordVisible = uiState.isPasswordVisible,
                        onTogglePasswordVisibility = viewModel::togglePasswordVisibility,
                        isLoading = uiState.isLoading,
                        errorMessage = uiState.errorMessage,
                        onChangeEmail = viewModel::goBackToEmail,
                        pidiendoEnlace = uiState.pidiendoEnlace,
                        onOlvide = {
                            keyboardController?.hide()
                            viewModel.pedirEnlaceDeContrasena()
                        },
                        onLogin = {
                            keyboardController?.hide()
                            viewModel.loginWithPassword(onLoginSuccess)
                        },
                    )
                    SignInStep.SUCURSAL -> Unit // se pinta arriba, fuera de este scroll
                }
            }
        }
    }

    // Mismo aviso que iOS («Restablecer contraseña» + OK), exista o no la cuenta.
    uiState.avisoContrasena?.let { aviso ->
        AvoqadoDialog(
            title = "Restablecer contraseña",
            onDismiss = viewModel::cerrarAvisoContrasena,
            actionButton = {
                PrimaryButton(text = "OK", onClick = viewModel::cerrarAvisoContrasena, fullWidth = true)
            },
        ) {
            Text(text = aviso, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** Con esta cantidad de sucursales o más, la pregunta trae buscador. */
internal const val BUSCADOR_DE_SUCURSALES_DESDE = 10

/** hz:23ae0a89:D3 · La primera vez en un aparato, quien tiene varias sucursales toca a cuál entra. La sugerida va primero, sin marcarla. */
@Composable
internal fun ElegirSucursal(
    sucursales: List<VenueData>,
    entrandoA: String?,
    aviso: String?,
    onElegir: (String) -> Unit,
) {
    var busqueda by rememberSaveable { mutableStateOf("") }
    val visibles = remember(sucursales, busqueda) {
        (sucursales.take(1) + sucursales.drop(1).sortedBy { sinAcentos(it.name) })
            .filter { sinAcentos(it.name).contains(sinAcentos(busqueda.trim())) }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 40.dp).imePadding()) {
        LazyColumn(Modifier.weight(1f, fill = false).testTag("elegir-sucursal")) {
            item {
                Text(
                    text = "¿A qué sucursal vas a entrar?",
                    style = MaterialTheme.typography.displayMedium,
                    modifier = Modifier.padding(top = 40.dp),
                )
                Text(
                    text = "La próxima vez, este aparato entra directo. Puedes cambiarla en Más › Sucursal.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.lg),
                )
            }
            if (sucursales.size >= BUSCADOR_DE_SUCURSALES_DESDE) {
                item {
                    SearchPillField(
                        query = busqueda,
                        onQueryChange = { busqueda = it },
                        placeholder = "Buscar sucursal",
                        modifier = Modifier.fillMaxWidth().padding(bottom = AvoqadoTheme.spacing.md),
                    )
                }
            }
            items(visibles, key = { it.id }) { sucursal ->
                VenueRow(
                    venue = sucursal.toStoredVenue(),
                    isSelected = false,
                    enabled = entrandoA == null,
                    entrando = entrandoA == sucursal.id,
                    onClick = { onElegir(sucursal.id) },
                )
                HorizontalDivider()
            }
            if (visibles.isEmpty()) {
                item { Text("Ninguna sucursal tiene ese nombre.", style = MaterialTheme.typography.bodyMedium) }
            }
        }
        // Debajo y no arriba: arriba bajaba la lista un renglón, y quien volvía a tocar en el mismo punto entraba a la sucursal de al lado
        // (visto en la tablet, 22-dic). Va fuera de la lista para que se vea aunque esté desplazada.
        if (aviso != null) {
            Spacer(Modifier.height(AvoqadoTheme.spacing.md))
            AuthErrorCard(errorMessage = aviso)
            Spacer(Modifier.height(AvoqadoTheme.spacing.md))
        }
    }
}

private tailrec fun Context.findFragmentActivity(): FragmentActivity? = when (this) {
    is FragmentActivity -> this
    is ContextWrapper -> baseContext.findFragmentActivity()
    else -> null
}

@Composable
private fun EmailStepContent(
    email: String,
    onEmailChange: (String) -> Unit,
    isEmailValid: Boolean,
    isLoading: Boolean,
    esperandoNavegador: Boolean,
    errorMessage: String?,
    onGoogle: () -> Unit,
    onCancelarGoogle: () -> Unit,
    canUseBiometric: Boolean,
    biometricEmail: String?,
    onNext: () -> Unit,
    onBiometricLogin: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "Iniciar sesión",
            style = MaterialTheme.typography.displayMedium,
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

        // Email field - 52dp height matching iOS
        OutlinedTextField(
            value = email,
            onValueChange = onEmailChange,
            label = { Text("Correo electrónico") },
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp),
            singleLine = true,
            shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Email,
                imeAction = ImeAction.Next,
            ),
            keyboardActions = KeyboardActions(onNext = { if (isEmailValid) onNext() }),
            trailingIcon = {
                if (canUseBiometric) {
                    IconButton(onClick = onBiometricLogin) {
                        Icon(
                            Icons.Filled.Fingerprint,
                            contentDescription = "Iniciar con biometría",
                            modifier = Modifier.size(AvoqadoTheme.dimensions.iconLarge),
                        )
                    }
                }
            },
        )

        if (canUseBiometric && biometricEmail != null) {
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xs))
            Text(
                text = biometricEmail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (errorMessage != null) {
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
            AuthErrorCard(errorMessage = errorMessage)
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

        AuthButton(
            text = "Siguiente",
            onClick = onNext,
            enabled = isEmailValid && !isLoading,
            isLoading = isLoading && !esperandoNavegador,
        )

        // hz:6bfcd3a1:D1: «o» y el botón estándar de Google (blanco, con borde, la «G» a la izquierda).
        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
        Text(
            text = "o",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )
        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
        OutlinedButton(
            onClick = onGoogle,
            enabled = !isLoading,
            modifier = Modifier.fillMaxWidth().height(52.dp),
            shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
            colors = ButtonDefaults.outlinedButtonColors(containerColor = Color.White, contentColor = Color(0xFF1F1F1F)),
        ) {
            Image(
                painter = painterResource(com.avoqado.pos.R.drawable.ic_google_g),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
            Text(text = "Continuar con Google", style = MaterialTheme.typography.titleMedium)
        }
        if (esperandoNavegador) {
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
            Text(
                text = "Termina en tu navegador…",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            TextButton(onClick = onCancelarGoogle, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                Text("Cancelar")
            }
        }
    }
}

@Composable
private fun PasswordStepContent(
    email: String,
    password: String,
    onPasswordChange: (String) -> Unit,
    isPasswordVisible: Boolean,
    onTogglePasswordVisibility: () -> Unit,
    isLoading: Boolean,
    errorMessage: String?,
    onChangeEmail: () -> Unit,
    pidiendoEnlace: Boolean,
    onOlvide: () -> Unit,
    onLogin: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "Bienvenido",
            style = MaterialTheme.typography.displayMedium,
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

        // Email + "Cambiar" link (underlined, not blue)
        Row {
            Text(
                text = email,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
            Text(
                text = "Cambiar",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textDecoration = TextDecoration.Underline,
                modifier = Modifier.clickable(onClick = onChangeEmail),
            )
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

        // Password field - 52dp height matching iOS
        OutlinedTextField(
            value = password,
            onValueChange = onPasswordChange,
            label = { Text("Contraseña") },
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp),
            singleLine = true,
            shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
            visualTransformation = if (isPasswordVisible) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { onLogin() }),
            trailingIcon = {
                IconButton(onClick = onTogglePasswordVisibility) {
                    Icon(
                        imageVector = if (isPasswordVisible) {
                            Icons.Filled.VisibilityOff
                        } else {
                            Icons.Filled.Visibility
                        },
                        contentDescription = if (isPasswordVisible) "Ocultar" else "Mostrar",
                    )
                }
            },
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))

        // «¿Olvidaste tu contraseña?» (subrayado, como iOS). Antes era sólo texto: tocarlo no hacía nada (1-nov-2026).
        if (pidiendoEnlace) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
        } else {
            Text(
                text = "¿Olvidaste tu contraseña?",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                textDecoration = TextDecoration.Underline,
                modifier = Modifier
                    .clickable(enabled = !isLoading, onClick = onOlvide)
                    .padding(vertical = AvoqadoTheme.spacing.xs),
            )
        }

        if (errorMessage != null) {
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
            AuthErrorCard(errorMessage = errorMessage)
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

        // Rectangular auth button (NOT pill)
        AuthButton(
            text = "Iniciar sesión",
            onClick = onLogin,
            enabled = password.length >= 4,
            isLoading = isLoading,
        )
    }
}

@Composable
private fun AuthErrorCard(errorMessage: String) {
    // C2 (16-nov): sin internet no es un error: el aviso va en gris, como el resto de los avisos de «Sin conexión».
    val sinConexion = com.avoqado.pos.auth.data.AuthRepository.esAvisoSinConexion(errorMessage)
    val color = if (sinConexion) MaterialTheme.colorScheme.onSurfaceVariant else Error
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                if (sinConexion) MaterialTheme.colorScheme.surfaceVariant else Error.copy(alpha = 0.1f),
                RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
            )
            .padding(AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (sinConexion) Icons.Filled.WifiOff else Icons.Filled.ErrorOutline,
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(20.dp),
        )
        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
        Text(
            text = errorMessage,
            style = MaterialTheme.typography.bodySmall,
            color = color,
        )
    }
}
