package com.avoqado.pos.customers.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.AutorizacionDeApertura
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.customers.data.AltaPinOtraVez
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.transactions.PantallaConAlta
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * hz:a3cf9914:D28: «Crear cliente» con candado (sin `customers:create` y con el PIN de gerente prendido) en Transacciones,
 * Devolución a saldo y Cambio. El PIN se pide al TOCAR «Crear»; el formulario lo usa en «Guardar» con el sello de la apertura.
 */
class CustomersViewModelAltaConPinTest {
    @get:Rule val main = MainDispatcherRule()

    /** El teclado del PIN sin pantalla: cuenta quién lo pide y con qué sello, y contesta lo que diga la prueba. */
    private class CoordinadorFalso : ManagerOverrideCoordinator(mockk(relaxed = true)) {
        val permisos = mutableListOf<String>()
        val sellos = mutableListOf<Long>()

        /** Teclados a la vista: sube al pedirlo y baja al contestar o al retirarlo (la espera se cancela). */
        var abiertos = 0
        private val respuestas = ArrayDeque<CompletableDeferred<String?>>()

        fun contesta(token: String?) = respuestas.addLast(CompletableDeferred(token))

        fun retiene(): CompletableDeferred<String?> = CompletableDeferred<String?>().also { respuestas.addLast(it) }

        override suspend fun autorizarApertura(permission: String, contexto: String?, sello: Long, sigue: () -> Boolean): String? {
            permisos += permission
            sellos += sello
            abiertos++
            try {
                return respuestas.removeFirst().await()
            } finally {
                abiertos--
            }
        }
    }

    private val repo = mockk<CustomersRepository>()
    private val coordinador = CoordinadorFalso()
    private val storage = mockk<SecureStorage>()
    private var generacion = 7L

    /** «PIN de gerente» del negocio, como lo tiene el aparato. */
    private val pin = MutableStateFlow(true)
    private val ajustes = mockk<TpvSettingsRepository>(relaxed = true) { every { managerPinOverrideEnabled } returns pin }

    /** Reloj falso (nanosegundos) del token de la apertura. */
    private var ahora = 0L
    private val vence = 46_000_000_000L

    private val ana = Customer("ana", firstName = "Ana", phone = "+525511112222")

    /** Lo que llegó al repositorio en cada POST: la autorización con que salió. */
    private val enviadas = mutableListOf<AutorizacionDeApertura?>()

    /** Lo que contesta el repositorio a cada POST, en orden (`Result` no puede ir en un `vararg`). */
    private fun repoContesta(primero: Result<Customer>, segundo: Result<Customer>? = null) {
        val cola = ArrayDeque<Result<Customer>>().apply { add(primero); segundo?.let { add(it) } }
        coEvery { repo.createCustomer(any(), any()) } coAnswers {
            enviadas += args[1] as AutorizacionDeApertura?
            cola.removeFirst()
        }
    }

    private fun vm(): CustomersViewModel {
        every { repo.clientesGuardados() } returns emptyList()
        every { storage.generacion } answers { generacion }
        return CustomersViewModel(repo, mockk<RoleManager>(relaxed = true), coordinador, ajustes, storage)
            .also { it.reloj = { ahora } }
    }

    /** «Crear» con candado y su PIN ya tecleado ([token]): el formulario quedó abierto. */
    private fun abiertoConCandado(token: String = "tok-1"): CustomersViewModel {
        val v = vm()
        coordinador.contesta(token)
        var abierto = 0
        v.abrirAltaConPin { abierto++ }
        assertEquals(1, abierto)
        return v
    }

    private fun guardar(v: CustomersViewModel) = v.createCustomer("Ana", null, "5511112222", null)

    @Test
    fun `sin candado, dos toques en Guardar son un solo envio`() {
        val v = vm()
        val viaje = CompletableDeferred<Result<Customer>>()
        coEvery { repo.createCustomer(any(), any()) } coAnswers { viaje.await() }
        val primero = guardar(v)
        assertEquals("el segundo toque es el mismo alta", primero, guardar(v))
        viaje.complete(Result.success(ana))
        coVerify(exactly = 1) { repo.createCustomer(any(), any()) }
        assertEquals(ana, v.altaTerminada.value?.cliente)
        assertFalse(v.isSaving.value)
    }

    @Test
    fun `abrirAltaConPin pide el PIN antes del formulario`() {
        val v = vm()
        val teclado = coordinador.retiene()
        var abierto = 0
        v.abrirAltaConPin { abierto++ }
        assertEquals(listOf("customers:create"), coordinador.permisos)
        assertEquals(listOf(7L), coordinador.sellos)
        assertEquals("el formulario espera al PIN", 0, abierto)
        teclado.complete("tok-1")
        assertEquals(1, abierto)
    }

    @Test
    fun `cancelar el PIN no abre el formulario`() {
        val v = vm()
        coordinador.contesta(null)
        var abierto = 0
        v.abrirAltaConPin { abierto++ }
        assertEquals(0, abierto)
    }

    @Test
    fun `dos toques en Crear - un teclado y un trabajo`() {
        val v = vm()
        val teclado = coordinador.retiene()
        var abierto = 0
        v.abrirAltaConPin { abierto++ }
        v.abrirAltaConPin { abierto++ }
        assertEquals(1, coordinador.sellos.size)
        assertEquals(1, coordinador.abiertos)
        teclado.complete("tok-1")
        assertEquals("un solo formulario", 1, abierto)
    }

    /** C3: el dueño apagó «PIN de gerente» con la lista abierta: el SERVIDOR rechazaría cualquier PIN, así que no sale teclado. */
    @Test
    fun `PIN de gerente apagado al tocar Crear con candado - ningun teclado ni formulario`() {
        val v = vm()
        pin.value = false
        coordinador.contesta("tok-1")
        var abierto = 0
        v.abrirAltaConPin { abierto++ }
        assertTrue("ningun teclado", coordinador.sellos.isEmpty())
        assertEquals(0, abierto)
    }

    @Test
    fun `cerrar la lista con el teclado abierto - teclado retirado, sin formulario y cero peticiones`() {
        val v = vm()
        repoContesta(Result.success(ana))
        val teclado = coordinador.retiene()
        var abierto = 0
        v.abrirAltaConPin { abierto++ }
        assertEquals(1, coordinador.abiertos)
        v.cancelarEspera()
        assertEquals("el teclado se retira", 0, coordinador.abiertos)
        teclado.complete("tok-tarde")
        assertEquals(0, abierto)
        assertTrue(enviadas.isEmpty())
        assertNull(v.altaTerminada.value)
    }

    @Test
    fun `cerrarAlta borra la autorizacion - el siguiente formulario sin candado sale sin token`() {
        val v = abiertoConCandado()
        repoContesta(Result.success(ana))
        v.cerrarAlta()
        // «Crear» sin candado: cerrarAlta() y el formulario.
        v.cerrarAlta()
        guardar(v)
        assertEquals(listOf<AutorizacionDeApertura?>(null), enviadas)
        assertEquals("solo el teclado de la primera apertura", 1, coordinador.sellos.size)
    }

    @Test
    fun `sin candado no hay teclado y el alta sale como hoy`() {
        val v = vm()
        repoContesta(Result.success(ana))
        val n = guardar(v)
        assertEquals(listOf<AutorizacionDeApertura?>(null), enviadas)
        assertTrue(coordinador.sellos.isEmpty())
        assertEquals(CustomersViewModel.AltaTerminada(n, cliente = ana), v.altaTerminada.value)
    }

    @Test
    fun `Guardar con el token de la apertura lo gasta - sale una vez`() {
        val v = abiertoConCandado()
        repoContesta(Result.success(ana))
        val n = guardar(v)
        assertEquals(listOf("tok-1"), enviadas.map { it?.token })
        assertEquals(7L, enviadas.single()?.sello)
        assertEquals(CustomersViewModel.AltaTerminada(n, cliente = ana), v.altaTerminada.value)
        assertFalse(v.isSaving.value)
    }

    @Test
    fun `Guardar tras vencer pide el PIN con el sello de la apertura`() {
        val v = abiertoConCandado()
        repoContesta(Result.success(ana))
        ahora += vence
        coordinador.contesta("tok-2")
        val n = guardar(v)
        assertEquals(listOf(7L, 7L), coordinador.sellos)
        assertEquals(listOf("tok-2"), enviadas.map { it?.token })
        assertEquals(7L, enviadas.single()?.sello)
        assertEquals(CustomersViewModel.AltaTerminada(n, cliente = ana), v.altaTerminada.value)
    }

    /** El segundo PIN va con el sello de la APERTURA: si ya entró otra persona, ni teclado ni POST. */
    @Test
    fun `Guardar tras vencer con otra persona adentro no pide el PIN ni manda`() {
        val v = abiertoConCandado()
        repoContesta(Result.success(ana))
        ahora += vence
        generacion = 8L
        val n = guardar(v)
        assertEquals("ningun segundo teclado", listOf(7L), coordinador.sellos)
        assertTrue(enviadas.isEmpty())
        assertEquals(CustomersViewModel.AltaTerminada(n, sinAutorizar = true), v.altaTerminada.value)
    }

    @Test
    fun `sinAutorizar no es error`() {
        val v = abiertoConCandado()
        ahora += vence
        coordinador.contesta(null)
        val n = guardar(v)
        val t = v.altaTerminada.value
        assertEquals(n, t?.numero)
        assertEquals(true, t?.sinAutorizar)
        assertNull(t?.error)
        assertNull(t?.cliente)
        assertTrue(enviadas.isEmpty())
        assertFalse(v.isSaving.value)
        // «Guardar» sigue disponible: el siguiente toque vuelve a pedir el PIN y manda.
        repoContesta(Result.success(ana))
        coordinador.contesta("tok-3")
        val n2 = guardar(v)
        assertEquals(3, coordinador.sellos.size)
        assertEquals(listOf("tok-3"), enviadas.map { it?.token })
        assertEquals(CustomersViewModel.AltaTerminada(n2, cliente = ana), v.altaTerminada.value)
    }

    @Test
    fun `dos toques en Guardar con el primer POST retenido - un POST, un numero y el selector elige al cliente`() {
        val v = abiertoConCandado()
        val suelta = CompletableDeferred<Result<Customer>>()
        coEvery { repo.createCustomer(any(), any()) } coAnswers {
            enviadas += args[1] as AutorizacionDeApertura?
            suelta.await()
        }
        val elegidas = mutableListOf<Customer>()
        val pantalla = PantallaConAlta(v, sobreviveAlGiro = false) { elegidas += it; cerrarFormulario() }
        pantalla.abrirFormulario()
        pantalla.guardar("Ana")
        val primero = pantalla.alta
        pantalla.guardar("Ana")
        assertEquals("el formulario se queda con el numero del primero", primero, pantalla.alta)
        coVerify(exactly = 1) { repo.createCustomer(any(), any()) }
        assertEquals("ningun teclado de mas", 1, coordinador.sellos.size)
        suelta.complete(Result.success(ana))
        pantalla.componer()
        pantalla.componer()
        assertEquals(listOf(ana), elegidas)
    }

    @Test
    fun `dos toques en Guardar con el token vencido - el segundo cae en la espera del PIN, un teclado y un POST`() {
        val v = abiertoConCandado()
        repoContesta(Result.success(ana))
        ahora += vence
        val teclado = coordinador.retiene()
        val elegidas = mutableListOf<Customer>()
        val pantalla = PantallaConAlta(v, sobreviveAlGiro = false) { elegidas += it; cerrarFormulario() }
        pantalla.abrirFormulario()
        pantalla.guardar("Ana")
        val primero = pantalla.alta
        pantalla.guardar("Ana")
        assertEquals(primero, pantalla.alta)
        assertEquals("el de abrir y uno mas", 2, coordinador.sellos.size)
        assertEquals(1, coordinador.abiertos)
        teclado.complete("tok-2")
        assertEquals(listOf("tok-2"), enviadas.map { it?.token })
        pantalla.componer()
        assertEquals(listOf(ana), elegidas)
    }

    @Test
    fun `AltaPinOtraVez pide el PIN otra vez una sola vez`() {
        val v = abiertoConCandado()
        repoContesta(Result.failure(AltaPinOtraVez), Result.success(ana))
        coordinador.contesta("tok-2")
        val n = guardar(v)
        assertEquals(listOf(7L, 7L), coordinador.sellos)
        assertEquals(listOf("tok-1", "tok-2"), enviadas.map { it?.token })
        assertEquals(CustomersViewModel.AltaTerminada(n, cliente = ana), v.altaTerminada.value)
    }

    @Test
    fun `AltaPinOtraVez dos veces da sinAutorizar sin bucle`() {
        val v = abiertoConCandado()
        repoContesta(Result.failure(AltaPinOtraVez), Result.failure(AltaPinOtraVez))
        coordinador.contesta("tok-2")
        val n = guardar(v)
        assertEquals(2, enviadas.size)
        assertEquals(2, coordinador.sellos.size)
        assertEquals(CustomersViewModel.AltaTerminada(n, sinAutorizar = true), v.altaTerminada.value)
        assertFalse(v.isSaving.value)
    }

    /** A lo más UN PIN de renovación por «Guardar»: el del token vencido ya lo gastó, el 403 renovable no pide otro. */
    @Test
    fun `Guardar tras vencer y AltaPinOtraVez da sinAutorizar con un solo teclado mas`() {
        val v = abiertoConCandado()
        repoContesta(Result.failure(AltaPinOtraVez))
        ahora += vence
        coordinador.contesta("tok-2")
        val n = guardar(v)
        assertEquals("el de abrir y uno mas", listOf(7L, 7L), coordinador.sellos)
        assertEquals(listOf("tok-2"), enviadas.map { it?.token })
        assertEquals(CustomersViewModel.AltaTerminada(n, sinAutorizar = true), v.altaTerminada.value)
        assertFalse(v.isSaving.value)
    }

    @Test
    fun `Guardar, cerrarAlta y llega el 403 renovable - cero teclados y cero POST mas`() {
        val v = abiertoConCandado()
        val enVuelo = CompletableDeferred<Result<Customer>>()
        coEvery { repo.createCustomer(any(), any()) } coAnswers {
            enviadas += args[1] as AutorizacionDeApertura?
            enVuelo.await()
        }
        guardar(v)
        v.cerrarAlta()
        enVuelo.complete(Result.failure(AltaPinOtraVez))
        assertEquals("solo el teclado de abrir", 1, coordinador.sellos.size)
        assertEquals(1, enviadas.size)
        assertNull("sin aviso", v.altaTerminada.value)
        assertFalse(v.isSaving.value)
    }

    @Test
    fun `cerrar con el segundo teclado abierto - teclado retirado, cero peticiones y sin aviso`() {
        val v = abiertoConCandado()
        repoContesta(Result.success(ana))
        ahora += vence
        coordinador.retiene()
        guardar(v)
        assertEquals(1, coordinador.abiertos)
        assertTrue(v.isSaving.value)
        v.cerrarAlta()
        assertEquals("el teclado se retira", 0, coordinador.abiertos)
        assertFalse(v.isSaving.value)
        assertTrue(enviadas.isEmpty())
        assertNull("sin un falso sinAutorizar", v.altaTerminada.value)
    }

    /**
     * C1: el PIN de renovación ya se entregó y el formulario se cierra ANTES de que «Guardar» se reanude. Dentro de una corrutina sin
     * despachador lo que se reanuda espera su turno en orden: el teclado entrega el token (y deja «Guardar» en la fila), luego el
     * cierre y luego «Guardar».
     */
    @Test
    fun `el PIN de renovacion llega y el formulario se cierra antes de seguir - cero POST y sin aviso`() {
        val v = abiertoConCandado()
        repoContesta(Result.success(ana))
        ahora += vence
        val teclado = coordinador.retiene()
        guardar(v)
        CoroutineScope(Dispatchers.Unconfined).launch {
            teclado.complete("tok-2")
            launch { v.cerrarAlta() }
        }
        assertEquals("el de abrir y el de renovar", 2, coordinador.sellos.size)
        assertTrue("ningun POST", enviadas.isEmpty())
        assertNull("sin aviso", v.altaTerminada.value)
        assertFalse(v.isSaving.value)
    }

    @Test
    fun `un rechazo con candado sale en el dialogo rojo con su texto y sin teclado`() {
        val v = abiertoConCandado()
        repoContesta(Result.failure(Exception("No tienes acceso a esta sucursal")))
        val n = guardar(v)
        assertEquals(CustomersViewModel.AltaTerminada(n, error = "No tienes acceso a esta sucursal"), v.altaTerminada.value)
        assertEquals("solo el teclado de abrir", 1, coordinador.sellos.size)
        assertEquals(listOf("tok-1"), enviadas.map { it?.token })
    }
}
