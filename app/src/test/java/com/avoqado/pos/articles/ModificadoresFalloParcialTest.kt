package com.avoqado.pos.articles

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.NO_SABEMOS_SI_SE_GUARDO
import com.avoqado.pos.articles.data.model.ArticleModifier
import com.avoqado.pos.articles.data.model.ModifierGroup
import com.avoqado.pos.articles.presentation.ArticlesViewModel
import com.avoqado.pos.articles.presentation.ArticlesViewModel.InlineModifier
import com.avoqado.pos.articles.presentation.modifiers.insumoAlGuardar
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * D4: el grupo se guarda en varios pasos. Si uno falla se detiene ahí y la hoja se queda abierta. Cada alta le avisa a la
 * hoja el id que le dio el servidor, así que en el reintento esa fila va por PATCH. Nada se reconoce por nombre: la hoja
 * sólo toca lo que abrió o lo que ella misma creó.
 *
 * El repositorio es un servidor de mentira que se porta como el de verdad: cada paso exitoso refresca la lista, y archivar
 * deja la fila con active=false. Lo que se comprueba al final es lo que quedó en el servidor.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ModificadoresFalloParcialTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val repository = mockk<ArticlesRepository>(relaxed = true)
    private val repositoryError = MutableStateFlow<String?>(null)
    private val listaViva = MutableStateFlow<List<ModifierGroup>>(emptyList())

    private val motivo = "No se pudo por una regla del servidor"
    private val respaldo = "No se pudo guardar el grupo de modificadores. Intenta de nuevo."

    private val enServidor = mutableListOf<ArticleModifier>()
    private val peticiones = mutableListOf<String>()
    private val avisosALaHoja = mutableListOf<Pair<Int, String>>()
    private var siguienteId = 1
    /** Las filas que la hoja debe regresar porque el SERVIDOR las dejó activas (D10). */
    private val siguenEnLaHoja = mutableListOf<String>()
    private var recargas = 0
    private var falla: (String) -> Boolean = { false }
    private var seCortaLaRespuesta: (String) -> Boolean = { false }
    private var motivoDelRechazo: String? = motivo
    private var loQueDevuelveLaLista: () -> List<ModifierGroup> = {
        listOf(ModifierGroup(id = "g", modifiers = enServidor.toList()))
    }

    /** Una petición: se rechaza, llega pero se pierde la respuesta, o se aplica y refresca la lista. */
    private fun responde(peticion: String, aplica: () -> Boolean): Boolean {
        peticiones += peticion
        if (falla(peticion)) {
            repositoryError.value = motivoDelRechazo
            return false
        }
        if (seCortaLaRespuesta(peticion)) {
            aplica()
            repositoryError.value = NO_SABEMOS_SI_SE_GUARDO
            return false
        }
        if (!aplica()) {
            repositoryError.value = "No existe: 404"
            return false
        }
        listaViva.value = loQueDevuelveLaLista()
        return true
    }

    /** `null` si no viajó: de una opción sólo sale lo que cambió (hz:212e7ce1:D2). */
    private fun nombreDe(payload: String) = Json.parseToJsonElement(payload).jsonObject["name"]?.jsonPrimitive?.content
    private fun precioDe(payload: String) = Json.parseToJsonElement(payload).jsonObject["price"]?.jsonPrimitive?.double
    private fun archivaPayload(payload: String) = Json.parseToJsonElement(payload).jsonObject["active"]?.jsonPrimitive?.booleanOrNull == false
    private fun activos() = enServidor.filter { it.active != false }

    private fun viewModel(): ArticlesViewModel {
        every { repository.products } returns MutableStateFlow(emptyList())
        every { repository.categories } returns MutableStateFlow(emptyList())
        every { repository.modifierGroups } returns listaViva
        every { repository.discounts } returns MutableStateFlow(emptyList())
        every { repository.coupons } returns MutableStateFlow(emptyList())
        every { repository.creditPacks } returns MutableStateFlow(emptyList())
        every { repository.isLoading } returns MutableStateFlow(false)
        every { repository.errorMessage } returns repositoryError
        every { repository.setError(any()) } answers { repositoryError.value = firstArg() }
        every { repository.clearError() } answers { repositoryError.value = null }

        coEvery { repository.updateModifierGroup("g", any()) } answers { responde("PATCH grupo") { true } }
        coEvery { repository.fetchModifierGroups() } answers {
            recargas++
            listaViva.value = loQueDevuelveLaLista()
            Result.success(Unit)
        }
        coEvery { repository.updateModifier("g", any(), any()) } answers {
            val id = secondArg<String>()
            val payload = thirdArg<String>()
            val archiva = archivaPayload(payload)
            responde(if (archiva) "ARCHIVA $id" else "PATCH $id") {
                val i = enServidor.indexOfFirst { it.id == id }
                if (i >= 0) {
                    enServidor[i] = if (archiva) {
                        enServidor[i].copy(active = false)
                    } else {
                        enServidor[i].copy(name = nombreDe(payload) ?: enServidor[i].name, price = precioDe(payload) ?: enServidor[i].price)
                    }
                }
                i >= 0
            }
        }
        coEvery { repository.addModifierToGroup("g", any()) } answers {
            val payload = secondArg<String>()
            var idNuevo: String? = null
            val aceptado = responde("POST ${nombreDe(payload)}") {
                idNuevo = "creado-${siguienteId++}"
                enServidor += ArticleModifier(id = idNuevo!!, name = nombreDe(payload)!!, price = precioDe(payload))
                true
            }
            idNuevo.takeIf { aceptado }
        }

        val storage = mockk<SecureStorage>()
        every { storage.planSnapshot } returns null
        every { storage.planTier } returns null
        every { storage.planExempt } returns false
        val refreshGateFactory = mockk<com.avoqado.pos.core.domain.refresh.RefreshGateFactory>()
        every { refreshGateFactory.create(any(), any()) } returns
            com.avoqado.pos.core.domain.refresh.RefreshGate(clock = { kotlin.time.Duration.ZERO })
        return ArticlesViewModel(repository, PlanManager(storage), refreshGateFactory, mockk<com.avoqado.pos.core.domain.RoleManager> { every { puedeEnArticulos(any()) } returns true; every { ocultaCostos } returns false })
    }

    /** La persona abre la hoja con lo que hoy hay en el servidor. */
    private fun abreLaHojaCon(vararg modificadores: ArticleModifier): List<ArticleModifier> {
        enServidor += modificadores
        listaViva.value = loQueDevuelveLaLista()
        return modificadores.toList()
    }

    private fun otroAparatoCrea(id: String, nombre: String, precio: Double) {
        enServidor += ArticleModifier(id = id, name = nombre, price = precio)
        listaViva.value = loQueDevuelveLaLista()
    }

    /** Guarda como la hoja de verdad: cada alta le pone su id a la fila, en la misma lista que se manda. */
    private fun TestScope.guardar(
        vm: ArticlesViewModel,
        originales: List<ArticleModifier>,
        hoja: MutableList<InlineModifier>,
    ): Boolean? {
        var resultado: Boolean? = null
        vm.updateModifierGroup(
            groupId = "g",
            name = "G",
            required = false,
            allowMultiple = false,
            originalModifiers = originales,
            currentModifiers = hoja.toList(),
            onModificadorCreado = { indice, id ->
                avisosALaHoja += indice to id
                hoja[indice] = hoja[indice].copy(id = id)
            },
            onResult = { resultado = it },
        )
        advanceUntilIdle()
        return resultado
    }

    private fun reintentoSinFallas() {
        falla = { false }
        seCortaLaRespuesta = { false }
        peticiones.clear()
    }

    private val viejo = ArticleModifier(id = "m-viejo", name = "Viejo", price = 1.0)
    private val uno = ArticleModifier(id = "m-uno", name = "Uno", price = 1.0)

    @Test
    fun `todo bien avisa true y hace cada paso en orden`() = runTest {
        val originales = abreLaHojaCon(viejo, uno)
        val hoja = mutableListOf(InlineModifier(id = "m-uno", name = "Uno", price = 2.0), InlineModifier(name = "Nuevo", price = 3.0))

        val resultado = guardar(viewModel(), originales, hoja)

        assertEquals(true, resultado)
        assertEquals(listOf("PATCH m-uno", "POST Nuevo", "PATCH grupo", "ARCHIVA m-viejo"), peticiones)
        assertEquals(listOf("Uno" to 2.0, "Nuevo" to 3.0), activos().map { it.name to it.price })
    }

    @Test
    fun `falla al archivar, avisa false con el motivo`() = runTest {
        val originales = abreLaHojaCon(viejo, uno)
        val hoja = mutableListOf(InlineModifier(id = "m-uno", name = "Uno", price = 2.0), InlineModifier(name = "Nuevo", price = 3.0))
        falla = { it == "ARCHIVA m-viejo" }

        val resultado = guardar(viewModel(), originales, hoja)

        assertEquals(false, resultado)
        // hz:5fad4f26:D10 (Codex r1 #3): lo demás ya se guardó; el motivo del SERVIDOR llega entero, con qué opción sigue activa.
        assertEquals("Se guardaron los demás cambios. «Viejo» sigue activa: $motivo", repositoryError.value)
        assertEquals(listOf("PATCH m-uno", "POST Nuevo", "PATCH grupo", "ARCHIVA m-viejo"), peticiones)
    }

    @Test
    fun `falla el PATCH de un existente, no crea los nuevos y avisa false`() = runTest {
        val originales = abreLaHojaCon(uno)
        val hoja = mutableListOf(InlineModifier(id = "m-uno", name = "Uno", price = 2.0), InlineModifier(name = "Nuevo", price = 3.0))
        falla = { it == "PATCH m-uno" }

        val resultado = guardar(viewModel(), originales, hoja)

        assertEquals(false, resultado)
        assertEquals(motivo, repositoryError.value)
        // Codex r3 de D4: las opciones van antes que el grupo; si una se rechaza, el grupo no se toca.
        assertEquals(listOf("PATCH m-uno"), peticiones)
    }

    @Test
    fun `falla el segundo POST, no sigue, avisa false y la hoja ya sabe el id del primero`() = runTest {
        val originales = abreLaHojaCon()
        val hoja = mutableListOf(
            InlineModifier(name = "Uno", price = 1.0),
            InlineModifier(name = "Dos", price = 2.0),
            InlineModifier(name = "Tres", price = 3.0),
        )
        falla = { it == "POST Dos" }

        val resultado = guardar(viewModel(), originales, hoja)

        assertEquals(false, resultado)
        assertEquals(motivo, repositoryError.value)
        assertEquals(listOf("POST Uno", "POST Dos"), peticiones)
        assertEquals(listOf(0 to "creado-1"), avisosALaHoja)
    }

    @Test
    fun `un paso rechazado sin motivo cae al texto propio`() = runTest {
        val originales = abreLaHojaCon(viejo)
        motivoDelRechazo = null
        falla = { it == "ARCHIVA m-viejo" }

        val resultado = guardar(viewModel(), originales, mutableListOf())

        assertEquals(false, resultado)
        assertEquals(respaldo, repositoryError.value)
    }

    @Test
    fun `primer intento, un modificador de otro aparato con el mismo nombre no se toca y el nuestro se crea`() = runTest {
        val originales = abreLaHojaCon()
        otroAparatoCrea("m-ajeno", "Queso", 9.0)
        val hoja = mutableListOf(InlineModifier(name = "Queso", price = 2.0))

        val resultado = guardar(viewModel(), originales, hoja)

        assertEquals(true, resultado)
        assertEquals(listOf("POST Queso", "PATCH grupo"), peticiones)
        assertEquals(listOf("m-ajeno" to 9.0, "creado-1" to 2.0), enServidor.map { it.id to it.price })
    }

    @Test
    fun `reintento, un modificador de otro aparato con el mismo nombre no se toca y el nuestro se crea`() = runTest {
        val originales = abreLaHojaCon()
        val hoja = mutableListOf(InlineModifier(name = "Uno", price = 1.0), InlineModifier(name = "Queso", price = 2.0))
        val vm = viewModel()
        falla = { it == "POST Queso" }
        assertEquals(false, guardar(vm, originales, hoja))
        otroAparatoCrea("m-ajeno-uno", "Uno", 8.0)
        otroAparatoCrea("m-ajeno-queso", "Queso", 9.0)

        reintentoSinFallas()
        val resultado = guardar(vm, originales, hoja)

        assertEquals(true, resultado)
        assertEquals(listOf("PATCH creado-1", "POST Queso", "PATCH grupo"), peticiones)
        assertEquals(
            setOf("creado-1" to 1.0, "m-ajeno-uno" to 8.0, "m-ajeno-queso" to 9.0, "creado-2" to 2.0),
            enServidor.map { it.id to it.price }.toSet(),
        )
    }

    @Test
    fun `reintento usa PATCH con el id recibido y no crea otro`() = runTest {
        val originales = abreLaHojaCon()
        val hoja = mutableListOf(InlineModifier(name = "Uno", price = 1.0), InlineModifier(name = "Dos", price = 2.0))
        val vm = viewModel()
        falla = { it == "POST Dos" }
        assertEquals(false, guardar(vm, originales, hoja))

        reintentoSinFallas()
        val resultado = guardar(vm, originales, hoja)

        assertEquals(true, resultado)
        assertEquals(listOf("PATCH creado-1", "POST Dos", "PATCH grupo"), peticiones)
        assertEquals(listOf("Uno", "Dos"), enServidor.map { it.name })
    }

    @Test
    fun `renombrar y cambiar el precio de un nuevo ya creado entre intentos no crea otro`() = runTest {
        val originales = abreLaHojaCon()
        val hoja = mutableListOf(InlineModifier(name = "Uno", price = 1.0), InlineModifier(name = "Dos", price = 2.0))
        val vm = viewModel()
        falla = { it == "POST Dos" }
        assertEquals(false, guardar(vm, originales, hoja))
        hoja[0] = hoja[0].copy(name = "Uno renombrado", price = 5.0)

        reintentoSinFallas()
        val resultado = guardar(vm, originales, hoja)

        assertEquals(true, resultado)
        assertEquals(listOf("Uno renombrado" to 5.0, "Dos" to 2.0), enServidor.map { it.name to it.price })
    }

    @Test
    fun `dos nuevos con el mismo nombre se crean los dos`() = runTest {
        val originales = abreLaHojaCon()
        val hoja = mutableListOf(InlineModifier(name = "Queso", price = 1.0), InlineModifier(name = "Queso", price = 1.0))

        val resultado = guardar(viewModel(), originales, hoja)

        assertEquals(true, resultado)
        assertEquals(listOf("POST Queso", "POST Queso", "PATCH grupo"), peticiones)
        assertEquals(listOf(0 to "creado-1", 1 to "creado-2"), avisosALaHoja)
    }

    @Test
    fun `dos nuevos con el mismo nombre, el reintento crea solo el que falta`() = runTest {
        val originales = abreLaHojaCon()
        val hoja = mutableListOf(InlineModifier(name = "Queso", price = 1.0), InlineModifier(name = "Queso", price = 1.0))
        val vm = viewModel()
        var quesos = 0
        falla = { it == "POST Queso" && ++quesos == 2 }
        assertEquals(false, guardar(vm, originales, hoja))

        reintentoSinFallas()
        val resultado = guardar(vm, originales, hoja)

        assertEquals(true, resultado)
        assertEquals(listOf("PATCH creado-1", "POST Queso", "PATCH grupo"), peticiones)
        assertEquals(listOf("Queso", "Queso"), enServidor.map { it.name })
    }

    @Test
    fun `el aviso a la hoja trae el indice de su lista aunque haya filas con isDeleted antes`() = runTest {
        val originales = abreLaHojaCon(viejo, uno)
        val hoja = mutableListOf(
            InlineModifier(id = "m-viejo", name = "Viejo", price = 1.0, isDeleted = true),
            InlineModifier(name = "Nuevo", price = 3.0),
            InlineModifier(id = "m-uno", name = "Uno", price = 1.0),
            InlineModifier(name = "Otro", price = 4.0),
        )

        val resultado = guardar(viewModel(), originales, hoja)

        assertEquals(true, resultado)
        assertEquals(listOf(1 to "creado-1", 3 to "creado-2"), avisosALaHoja)
        assertEquals(listOf("m-viejo", "creado-1", "m-uno", "creado-2"), hoja.map { it.id })
    }

    @Test
    fun `reintento donde ya se archivo no vuelve a archivar`() = runTest {
        val originales = abreLaHojaCon(viejo, uno)
        val vm = viewModel()
        falla = { it == "ARCHIVA m-uno" }
        assertEquals(false, guardar(vm, originales, mutableListOf()))

        reintentoSinFallas()
        val resultado = guardar(vm, originales, mutableListOf())

        assertEquals(true, resultado)
        assertEquals(listOf("PATCH grupo", "ARCHIVA m-uno"), peticiones)
        assertTrue(activos().isEmpty())
    }

    // hz:5fad4f26:D10 (Codex r2 #6): antes decía «No se pudo guardar» y había que reintentar; la relectura ya sabía que sí quedó.
    @Test
    fun `si archivar llego pero se perdio la respuesta, la relectura lo confirma y se cierra como guardado`() = runTest {
        val originales = abreLaHojaCon(viejo, uno)
        val hoja = listOf(InlineModifier(id = "m-uno", name = "Uno", price = 2.0))
        seCortaLaRespuesta = { it == "ARCHIVA m-viejo" }

        val resultado = guardarGrupoRequerido(viewModel(), originales, hoja, minimo = 1, multiple = false)

        assertEquals(true, resultado)
        assertEquals(listOf("PATCH m-uno", "PATCH grupo", "ARCHIVA m-viejo"), peticiones)
        assertEquals(1, recargas)
        assertNull(repositoryError.value)
        assertTrue(siguenEnLaHoja.isEmpty())
    }

    @Test
    fun `se pierde la respuesta y la relectura tampoco llega, no se da por guardado ni por activo`() = runTest {
        val originales = abreLaHojaCon(viejo, uno)
        val hoja = listOf(InlineModifier(id = "m-uno", name = "Uno", price = 2.0))
        seCortaLaRespuesta = { it == "ARCHIVA m-viejo" }
        val vm = viewModel()
        coEvery { repository.fetchModifierGroups() } answers {
            recargas++
            Result.failure(Exception("sin red"))
        }

        assertEquals(false, guardarGrupoRequerido(vm, originales, hoja, minimo = 1, multiple = false))
        assertTrue(siguenEnLaHoja.isEmpty())
    }

    /** hz:212e7ce1:D2: «sigue activa: no sabemos si se guardó» se contradice, y «Guardar» otra vez sólo la archiva si la hoja la sigue dando por quitada. */
    @Test
    fun `se corto al quitar una opcion y no se pudo releer, la hoja no la regresa y Guardar otra vez la archiva`() = runTest {
        val originales = abreLaHojaCon(viejo, uno)
        val hoja = listOf(InlineModifier(id = "m-uno", name = "Uno", price = 1.0))
        falla = { it == "ARCHIVA m-viejo" }
        motivoDelRechazo = NO_SABEMOS_SI_SE_GUARDO
        val vm = viewModel()
        coEvery { repository.fetchModifierGroups() } returns Result.failure(Exception("sin red"))

        assertEquals(false, guardarGrupoRequerido(vm, originales, hoja, minimo = 1, multiple = false))
        assertEquals(NO_SABEMOS_SI_SE_GUARDO, repositoryError.value)
        assertTrue(siguenEnLaHoja.isEmpty())

        reintentoSinFallas()
        assertEquals(true, guardarGrupoRequerido(vm, originales, hoja, minimo = 1, multiple = false))
        assertEquals(listOf("m-uno"), activos().map { it.id })
    }

    // hz:5fad4f26:D10 (Codex r3 #6): una consulta que ya iba en camino alcanzó a verlo archivado (y otro GERENTE pudo reactivarlo
    // después), pero la ÚLTIMA relectura falló: la copia en memoria no confirma nada, sigue «No se pudo guardar».
    @Test
    fun `la lista en memoria lo ve archivado pero la ultima relectura fallo, no se da por guardado`() = runTest {
        val originales = abreLaHojaCon(viejo, uno)
        val hoja = listOf(InlineModifier(id = "m-uno", name = "Uno", price = 2.0))
        seCortaLaRespuesta = { it == "ARCHIVA m-viejo" }
        val vm = viewModel()
        coEvery { repository.fetchModifierGroups() } answers {
            recargas++
            listaViva.value = loQueDevuelveLaLista() // la consulta en vuelo: ya lo ve archivado
            Result.failure(Exception("sin red"))
        }

        assertEquals(false, guardarGrupoRequerido(vm, originales, hoja, minimo = 1, multiple = false))
        assertTrue(listaViva.value.first().modifiers.orEmpty().none { it.id == "m-viejo" && it.active != false })
        assertEquals(NO_SABEMOS_SI_SE_GUARDO, repositoryError.value)
        assertTrue(siguenEnLaHoja.isEmpty())
    }

    private val sinConexion = "Sin conexión. Revisa la red e inténtalo de nuevo."

    /** El SERVIDOR ya no contesta ninguna lista, y las altas y cambios que sí entran tampoco la refrescan. */
    private fun laListaYaNoSeLee() {
        val comoEstaba = listaViva.value
        loQueDevuelveLaLista = { comoEstaba }
        coEvery { repository.fetchModifierGroups() } returns Result.failure(Exception("sin red"))
    }

    /** hz:212e7ce1:D2 (Codex r1 #1): el alta entró y la lista no se pudo refrescar, así que no la conoce; la hoja sí sabe su id. */
    @Test
    fun `una opcion que creo la hoja y luego quito se archiva aunque la lista no la conozca`() = runTest {
        val originales = abreLaHojaCon(uno)
        val vm = viewModel()
        laListaYaNoSeLee()
        val hoja = mutableListOf(InlineModifier(id = "m-uno", name = "Uno", price = 1.0), InlineModifier(name = "A", price = 2.0), InlineModifier(name = "B", price = 3.0))
        falla = { it == "POST B" }
        assertEquals(false, guardar(vm, originales, hoja))

        hoja[1] = hoja[1].copy(isDeleted = true)
        hoja.removeAt(2)
        reintentoSinFallas()

        assertEquals(true, guardar(vm, originales, hoja))
        assertEquals(listOf("m-uno"), activos().map { it.id })
    }

    /** hz:212e7ce1:D2 (Codex r1 #4): la primera vez sí se archivó; sin poder leer la lista, la hoja no la regresa ni dice que sigue activa. */
    @Test
    fun `quitar una opcion con dos cortes seguidos no la regresa a la hoja`() = runTest {
        val originales = abreLaHojaCon(viejo, uno)
        val hoja = listOf(InlineModifier(id = "m-uno", name = "Uno", price = 1.0))
        val vm = viewModel()
        laListaYaNoSeLee()
        seCortaLaRespuesta = { it == "ARCHIVA m-viejo" }
        assertEquals(false, guardarGrupoRequerido(vm, originales, hoja, minimo = 1, multiple = false))

        motivoDelRechazo = sinConexion
        falla = { it == "ARCHIVA m-viejo" }
        assertEquals(false, guardarGrupoRequerido(vm, originales, hoja, minimo = 1, multiple = false))

        assertEquals(sinConexion, repositoryError.value)
        assertTrue(siguenEnLaHoja.isEmpty())
    }

    @Test
    fun `quitar dos opciones, entra la primera y se corta en la segunda, no regresa ninguna`() = runTest {
        val dos = ArticleModifier(id = "m-dos", name = "Dos", price = 1.0)
        val originales = abreLaHojaCon(viejo, dos, uno)
        val vm = viewModel()
        laListaYaNoSeLee()
        motivoDelRechazo = sinConexion
        falla = { it == "ARCHIVA m-dos" }

        assertEquals(false, guardarGrupoRequerido(vm, originales, listOf(InlineModifier(id = "m-uno", name = "Uno", price = 1.0)), minimo = 1, multiple = false))

        assertEquals(sinConexion, repositoryError.value)
        assertTrue(siguenEnLaHoja.isEmpty())
    }

    /** hz:212e7ce1:D2 (Codex r1 #5): la relectura puede tardar más que el aviso de abajo, que al irse limpia el motivo. */
    @Test
    fun `el aviso de que no sabemos sobrevive a una relectura lenta`() = runTest {
        val originales = abreLaHojaCon(viejo, uno)
        val vm = viewModel()
        seCortaLaRespuesta = { it == "ARCHIVA m-viejo" }
        coEvery { repository.fetchModifierGroups() } answers {
            if (recargas++ == 0) repositoryError.value = null
            Result.failure(Exception("sin red"))
        }

        assertEquals(false, guardarGrupoRequerido(vm, originales, listOf(InlineModifier(id = "m-uno", name = "Uno", price = 1.0)), minimo = 1, multiple = false))
        assertEquals(NO_SABEMOS_SI_SE_GUARDO, repositoryError.value)
    }

    @Test
    fun `un modificador de otro aparato en la lista viva no se archiva ni se toca`() = runTest {
        val originales = abreLaHojaCon(uno)
        otroAparatoCrea("m-ajeno", "Ajeno", 9.0)

        val resultado = guardar(viewModel(), originales, mutableListOf(InlineModifier(id = "m-uno", name = "Uno", price = 2.0)))

        assertEquals(true, resultado)
        assertEquals(listOf("PATCH m-uno", "PATCH grupo"), peticiones)
        assertEquals(listOf("m-uno", "m-ajeno"), enServidor.map { it.id })
    }

    @Test
    fun `un nuevo que se llama igual que uno que ya estaba se crea y no pisa al original`() = runTest {
        val originales = abreLaHojaCon(uno)
        val hoja = mutableListOf(InlineModifier(id = "m-uno", name = "Uno", price = 1.0), InlineModifier(name = "Uno", price = 7.0))

        val resultado = guardar(viewModel(), originales, hoja)

        assertEquals(true, resultado)
        assertEquals(listOf("Uno" to 1.0, "Uno" to 7.0), enServidor.map { it.name to it.price })
    }

    @Test
    fun `D8, eliminar una fila existente la archiva y no la borra`() = runTest {
        val originales = abreLaHojaCon(viejo, uno)
        val hoja = mutableListOf(
            InlineModifier(id = "m-viejo", name = "Viejo", price = 1.0, isDeleted = true),
            InlineModifier(id = "m-uno", name = "Uno", price = 1.0),
        )

        val resultado = guardar(viewModel(), originales, hoja)

        assertEquals(true, resultado)
        assertEquals(listOf("PATCH grupo", "ARCHIVA m-viejo"), peticiones)
        assertEquals(listOf("m-viejo" to false, "m-uno" to null), enServidor.map { it.id to it.active })
    }

    @Test
    fun `D8, archivar manda solo active false para no pisar nombre ni precio`() = runTest {
        val originales = abreLaHojaCon(viejo)
        val mandado = slot<String>()
        val vm = viewModel()
        coEvery { repository.updateModifier("g", "m-viejo", capture(mandado)) } returns true

        guardar(vm, originales, mutableListOf(InlineModifier(id = "m-viejo", name = "Otro", price = 9.0, isDeleted = true)))

        assertEquals("""{"active":false}""", mandado.captured)
    }

    @Test
    fun `D8, una fila creada en un intento anterior y luego eliminada tambien se archiva`() = runTest {
        val originales = abreLaHojaCon()
        val hoja = mutableListOf(InlineModifier(name = "Uno", price = 1.0), InlineModifier(name = "Dos", price = 2.0))
        val vm = viewModel()
        falla = { it == "POST Dos" }
        assertEquals(false, guardar(vm, originales, hoja))
        hoja[0] = hoja[0].copy(isDeleted = true)

        reintentoSinFallas()
        val resultado = guardar(vm, originales, hoja)

        assertEquals(true, resultado)
        assertEquals(listOf("POST Dos", "PATCH grupo", "ARCHIVA creado-1"), peticiones)
        assertEquals(listOf("Dos"), activos().map { it.name })
    }

    @Test
    fun `D8, la hoja de edicion no ofrece los archivados y uno ya archivado no se reenvia`() = runTest {
        val archivado = ArticleModifier(id = "m-arch", name = "Archivado", price = 1.0, active = false)
        val grupo = ModifierGroup(id = "g", modifiers = listOf(archivado, uno))

        assertEquals(listOf("m-uno"), grupo.modificadoresEditables().map { it.id })

        val originales = abreLaHojaCon(archivado, uno)
        val resultado = guardar(viewModel(), originales, mutableListOf(InlineModifier(id = "m-uno", name = "Uno", price = 2.0)))

        assertEquals(true, resultado)
        assertEquals(listOf("PATCH m-uno", "PATCH grupo"), peticiones)
    }

    private fun TestScope.guardarGrupoRequerido(
        vm: ArticlesViewModel,
        originales: List<ArticleModifier>,
        hoja: List<InlineModifier>,
        minimo: Int?,
        multiple: Boolean,
    ): Boolean? {
        var resultado: Boolean? = null
        vm.updateModifierGroup(
            groupId = "g",
            name = "G",
            required = true,
            allowMultiple = multiple,
            minSelections = minimo,
            originalModifiers = originales,
            currentModifiers = hoja,
            onSiguenActivas = { siguenEnLaHoja += it },
            onResult = { resultado = it },
        )
        advanceUntilIdle()
        return resultado
    }

    // hz:5fad4f26:D10: si quitar deja el grupo sin vender lo decide el SERVIDOR (`minimoDelGrupo.ts`): cuenta las opciones que se
    // repiten, que la hoja no ve. La hoja ya no cuenta filas; si el SERVIDOR dice que no, su motivo llega a la hoja y la opción sigue.
    private val noAlcanza = "La caja no podría vender los productos con este grupo: pide elegir 2 y con estas opciones sólo se pueden elegir 1. Agrega opciones o baja el mínimo."

    @Test
    fun `D8, quitar de mas lo rechaza el SERVIDOR con su motivo y la opcion sigue activa`() = runTest {
        val originales = abreLaHojaCon(viejo, uno)
        val hoja = listOf(
            InlineModifier(id = "m-viejo", name = "Viejo", price = 1.0, isDeleted = true),
            InlineModifier(id = "m-uno", name = "Uno", price = 1.0),
        )
        falla = { it == "ARCHIVA m-viejo" }
        motivoDelRechazo = noAlcanza

        val resultado = guardarGrupoRequerido(viewModel(), originales, hoja, minimo = 2, multiple = true)

        assertEquals(false, resultado)
        assertEquals("Se guardaron los demás cambios. «Viejo» sigue activa: $noAlcanza", repositoryError.value)
        assertEquals(listOf("m-viejo", "m-uno"), activos().map { it.id })
    }

    // Codex r1 #3 de D10: el nombre y el precio ya se guardaron cuando el SERVIDOR rechaza quitar «Roja». La hoja no puede decir sólo
    // «No se pudo guardar» ni esconder «Roja» como si se hubiera quitado: recarga el grupo, la regresa y dice qué sí se guardó.
    @Test
    fun `D10, rechazado tras guardar un precio, la hoja recarga, regresa Roja y dice que se guardo y por que sigue`() = runTest {
        val originales = abreLaHojaCon(
            ArticleModifier(id = "m-verde", name = "Verde", price = 1.0),
            ArticleModifier(id = "m-roja", name = "Roja", price = 0.0),
        )
        val hoja = listOf(
            InlineModifier(id = "m-verde", name = "Verde", price = 2.0),
            InlineModifier(id = "m-roja", name = "Roja", price = 0.0, isDeleted = true),
        )
        falla = { it == "ARCHIVA m-roja" }
        motivoDelRechazo = noAlcanza
        val vm = viewModel()
        recargas = 0

        val resultado = guardarGrupoRequerido(vm, originales, hoja, minimo = 2, multiple = true)

        assertEquals(false, resultado)
        assertEquals("Se guardaron los demás cambios. «Roja» sigue activa: $noAlcanza", repositoryError.value)
        assertEquals(listOf("m-roja"), siguenEnLaHoja)
        assertTrue(recargas >= 1)
        assertEquals(2.0, enServidor.first { it.id == "m-verde" }.price)
        assertEquals(listOf("m-verde", "m-roja"), activos().map { it.id })
    }

    @Test
    fun `D10, con Verde repetible el SERVIDOR deja quitar Roja de un grupo que pide 2 y se archiva`() = runTest {
        val originales = abreLaHojaCon(
            ArticleModifier(id = "m-verde", name = "Verde", price = 0.0),
            ArticleModifier(id = "m-roja", name = "Roja", price = 0.0),
        )
        val hoja = listOf(
            InlineModifier(id = "m-verde", name = "Verde", price = 0.0),
            InlineModifier(id = "m-roja", name = "Roja", price = 0.0, isDeleted = true),
        )

        assertEquals(true, guardarGrupoRequerido(viewModel(), originales, hoja, minimo = 2, multiple = true))
        assertEquals(listOf("m-verde"), activos().map { it.id })
    }

    @Test
    fun `D8, quitar dejando las opciones que pide el minimo si se guarda`() = runTest {
        val originales = abreLaHojaCon(viejo, uno)
        val hoja = listOf(
            InlineModifier(id = "m-viejo", name = "Viejo", price = 1.0, isDeleted = true),
            InlineModifier(id = "m-uno", name = "Uno", price = 1.0),
        )

        assertEquals(true, guardarGrupoRequerido(viewModel(), originales, hoja, minimo = 1, multiple = true))
    }

    @Test
    fun `D8, editar un grupo que ya no alcanza el minimo sin quitar nada no se bloquea`() = runTest {
        val originales = abreLaHojaCon(uno)
        val hoja = listOf(InlineModifier(id = "m-uno", name = "Uno renombrado", price = 1.0))

        assertEquals(true, guardarGrupoRequerido(viewModel(), originales, hoja, minimo = 2, multiple = true))
    }

    @Test
    fun `D8, si no se cambio el insumo se conserva, y si se cambio manda lo elegido`() {
        assertEquals("insumo-1", insumoAlGuardar(rastrea = true, elegido = null, actual = "insumo-1", cambioElInsumo = false))
        assertEquals("insumo-2", insumoAlGuardar(rastrea = true, elegido = "insumo-2", actual = "insumo-1", cambioElInsumo = true))
        assertNull(insumoAlGuardar(rastrea = true, elegido = null, actual = "insumo-1", cambioElInsumo = true))
        assertNull(insumoAlGuardar(rastrea = false, elegido = "insumo-2", actual = "insumo-1", cambioElInsumo = true))
    }

    @Test
    fun `D8, si falla crear la opcion nueva no se archiva la que iba a reemplazar`() = runTest {
        val originales = abreLaHojaCon(uno)
        val hoja = mutableListOf(
            InlineModifier(id = "m-uno", name = "Uno", price = 1.0, isDeleted = true),
            InlineModifier(name = "Nueva", price = 2.0),
        )
        falla = { it == "POST Nueva" }

        assertEquals(false, guardar(viewModel(), originales, hoja))

        assertEquals(listOf("POST Nueva"), peticiones)
        assertEquals(listOf("m-uno"), activos().map { it.id })
    }

    @Test
    fun `sin el grupo en la lista viva usa los originales tal cual`() = runTest {
        val originales = abreLaHojaCon(viejo, uno)
        loQueDevuelveLaLista = { emptyList() }
        listaViva.value = emptyList()

        val resultado = guardar(viewModel(), originales, mutableListOf(InlineModifier(id = "m-uno", name = "Uno", price = 2.0)))

        assertEquals(true, resultado)
        assertEquals(listOf("PATCH m-uno", "PATCH grupo", "ARCHIVA m-viejo"), peticiones)
    }

    @Test
    fun `un grupo que llega sin su lista de modificadores tampoco cancela el archivado`() = runTest {
        val originales = abreLaHojaCon(viejo, uno)
        loQueDevuelveLaLista = { listOf(ModifierGroup(id = "g", modifiers = null)) }
        listaViva.value = loQueDevuelveLaLista()

        val resultado = guardar(viewModel(), originales, mutableListOf(InlineModifier(id = "m-uno", name = "Uno", price = 2.0)))

        assertEquals(true, resultado)
        assertEquals(listOf("PATCH m-uno", "PATCH grupo", "ARCHIVA m-viejo"), peticiones)
    }
}

/** D4: el alta devuelve el id que creó el servidor, y un 2xx sin id no pasa por alta confirmada. */
class AltaDeModificadorRepositorioTest {
    private fun repositorio(cuerpoDelAlta: String) = ArticlesRepository(
        mockk<SecureStorage> { every { venueId } returns "venue-1"; every { generacion } returns 0L },
        mockk<OkHttpClient> {
            every { newCall(any()) } answers {
                val request = firstArg<Request>()
                val esAlta = request.method == "POST"
                mockk<Call> {
                    every { execute() } returns Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(if (esAlta) 201 else 200)
                        .message("Respuesta")
                        .body((if (esAlta) cuerpoDelAlta else "[]").toResponseBody("application/json".toMediaType()))
                        .build()
                }
            }
        },
        mockk(relaxed = true),
    )

    @Test
    fun `devuelve el id que manda el servidor en la raiz de la respuesta`() = runTest {
        val repository = repositorio("""{"id":"cm0modificador","groupId":"grupo-1","name":"Queso","price":"2"}""")

        assertEquals("cm0modificador", repository.addModifierToGroup("grupo-1", "{}"))
        assertNull(repository.errorMessage.value)
    }

    @Test
    fun `un 2xx del que no se puede leer el id no se da por creado y lo dice`() = runTest {
        listOf("<html>Portal del WiFi</html>", "{}", """{"id":""}""", "").forEach { cuerpo ->
            val repository = repositorio(cuerpo)

            assertNull(cuerpo, repository.addModifierToGroup("grupo-1", "{}"))
            assertTrue(cuerpo, repository.errorMessage.value.orEmpty().contains("No pudimos confirmar"))
        }
    }
}
