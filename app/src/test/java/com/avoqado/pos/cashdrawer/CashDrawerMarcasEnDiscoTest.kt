package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:211a4ce9:D3: la cola y las marcas de la caja usan el resultado del disco. Si el disco no las guarda, el cierre no se da por
 * bueno: sigue en la cola, se reintenta solo y la CAJERA ve «No se pudo guardar el cierre» ([CashDrawerRepository.CierreNoGuardado]).
 *
 * El `SecureStorage` real lanza [SecureStorage.NoSeGuardoEnDisco] cuando el disco no guarda ni al segundo intento; aquí se simula
 * con el almacén en memoria que lanza (y, como en ANDROID, a veces deja la memoria ya cambiada).
 */
class CashDrawerMarcasEnDiscoTest {

    private val barra = "cmsrvcajabarra000000000001"

    private fun repo(almacen: AlmacenDelCierre, client: OkHttpClient, dao: FakeCashDrawerDao) = CashDrawerRepository(
        dao = dao, secureStorage = almacen.st, client = client, pendingCashSales = sinCobrosEnCola(), conectividad = conectividadDePrueba(),
    )

    private fun cierres(llamadas: List<LlamadaCapturada>) = llamadas.filter { it.path.endsWith("/cash-drawer/close") }

    private fun yaCerrada(id: String) = 409 to """
        {"success":false,"code":"CAJA_YA_CERRADA","message":"Esta caja ya se cerró en otro aparato o desde el panel",
         "corte":{"sessionId":"$id","closedAt":"${isoDe(haceMinutos(3))}","cierreAutomatico":false}}
    """.trimIndent()

    private fun reintentoCorto(id: String) =
        200 to """{"success":true,"data":{"sessionId":"$id","status":"CLOSED","closedAt":"${isoDe(haceMinutos(1))}","reintento":true}}"""

    /**
     * ANDROID: la memoria de `SharedPreferences` ya trae el cierre aunque el disco falle. Antes la relectura decía «guardado», la
     * caja se cerraba aquí y, si el proceso moría antes de mandarlo, el cierre se perdía. Ahora no se cierra nada.
     */
    @Test
    fun `P1 ANDROID si el disco no guarda la cola el cierre no se da por guardado aunque la memoria lo traiga`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = AlmacenDelCierre()
        every { almacen.st.setPendingDrawerOpsJson(any(), any()) } answers {
            almacen.cola = secondArg() // la memoria ya cambió…
            throw SecureStorage.NoSeGuardoEnDisco("pendingDrawerOps.$VENUE_ID") // …pero el disco no
        }
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(almacen, clienteDelCierre(llamadas) { emptyMap() }, dao)

        val error = runCatching { repo.closeSession(barra, 480_000, null) }.exceptionOrNull()

        assertTrue("se dice que no se guardó: $error", error is CashDrawerRepository.CierreNoGuardado)
        assertEquals("la caja sigue abierta", "OPEN", dao.getSession(barra)?.status)
        assertNull(dao.getSession(barra)?.actualAmountCents)
        assertTrue("nada salió al servidor", cierres(llamadas).isEmpty())
    }

    /**
     * El 409 `CAJA_YA_CERRADA` llega justo cuando el disco no guarda la marca «la cerró otro aparato». Antes la marca se perdía y el
     * cierre salía de la cola: la CAJERA veía un cierre bueno, sin «Tu conteo no se guardó». Ahora sigue en la cola, la cajera ve
     * «No se pudo guardar el cierre» y, con el disco bien, el reintento deja la marca.
     */
    @Test
    fun `P1 el 409 con el disco fallando deja el cierre en la cola y avisa que no se guardo`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = AlmacenDelCierre()
        var discoMalo = true
        every { almacen.st.setDrawerClosedElsewhereJson(any(), any()) } answers {
            if (discoMalo) throw SecureStorage.NoSeGuardoEnDisco("drawerClosedElsewhere.$VENUE_ID")
            almacen.yaCerradas = secondArg()
        }
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(almacen, clienteDelCierre(llamadas) { mapOf("/cash-drawer/close" to yaCerrada(barra)) }, dao)

        val error = runCatching { repo.closeSession(barra, 480_000, null) }.exceptionOrNull()

        assertTrue("la cajera ve que no se guardó: $error", error is CashDrawerRepository.CierreNoGuardado)
        assertTrue("el cierre sigue en la cola", repo.tieneCierrePendiente(barra))
        assertFalse("sin marca todavía", repo.laCerroOtroAparato(barra))
        assertTrue("el corte no se da por bueno", repo.corteDe(barra)!!.estado.porConfirmar)

        // «Intenta de nuevo» con el disco ya bien: el MISMO cierre (misma llave) se reproduce y deja la marca.
        discoMalo = false
        val cerrada = repo.closeSession(barra, 480_000, null)

        assertTrue("ahora sí: la cerró otro aparato", cerrada?.laCerroOtroAparato == true)
        assertFalse("el cierre salió de la cola", repo.tieneCierrePendiente(barra))
        assertEquals("el aviso «Tu conteo no se guardó» queda por ver", listOf(barra), repo.avisosDeCajaYaCerradaSinVer())
        assertEquals("una sola llave en todos los envíos", 1, cierres(llamadas).map { llaveDe(it.body) }.toSet().size)
    }

    /** Lo mismo sin que la cajera toque nada: la sincronización reintenta el cierre y deja la marca en cuanto el disco guarda. */
    @Test
    fun `P1 la sincronizacion reintenta el cierre cuya marca no se guardo`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = AlmacenDelCierre()
        var discoMalo = true
        every { almacen.st.setDrawerClosedElsewhereJson(any(), any()) } answers {
            if (discoMalo) throw SecureStorage.NoSeGuardoEnDisco("drawerClosedElsewhere.$VENUE_ID")
            almacen.yaCerradas = secondArg()
        }
        val rutas = mutableMapOf<String, Pair<Int, String>>()
        val repo = repo(almacen, clienteDelCierre(mutableListOf()) { rutas }, dao)
        repo.closeSession(barra, 480_000, null) // sin red: queda en la cola

        rutas["/cash-drawer/close"] = yaCerrada(barra)
        repo.reproducirPendientes()
        assertTrue("la marca no se guardó: sigue en la cola", repo.tieneCierrePendiente(barra))

        discoMalo = false
        repo.reproducirPendientes()

        assertFalse(repo.tieneCierrePendiente(barra))
        assertTrue(repo.laCerroOtroAparato(barra))
    }

    /** El 200 corto con el disco fallando: el cierre no sale de la cola (su corte sigue «por confirmar») y se reintenta. */
    @Test
    fun `P1 el 200 corto con el disco fallando no saca el cierre de la cola`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = AlmacenDelCierre()
        var discoMalo = true
        every { almacen.st.setDrawerCortesPorVerificarJson(any(), any()) } answers {
            if (discoMalo) throw SecureStorage.NoSeGuardoEnDisco("drawerCortesPorVerificar.$VENUE_ID")
            almacen.porVerificar = secondArg()
        }
        val rutas = mutableMapOf<String, Pair<Int, String>>()
        val repo = repo(almacen, clienteDelCierre(mutableListOf()) { rutas }, dao)
        repo.closeSession(barra, 480_000, null) // sin red

        rutas["/cash-drawer/close"] = reintentoCorto(barra)
        repo.reproducirPendientes()

        assertTrue("sigue en la cola", repo.tieneCierrePendiente(barra))
        assertTrue("el corte sigue por confirmar", repo.corteDe(barra)!!.estado.porConfirmar)

        discoMalo = false
        repo.reproducirPendientes()

        assertFalse("ya salió de la cola", repo.tieneCierrePendiente(barra))
        assertTrue("y su corte sigue por confirmar hasta el historial", repo.corteDe(barra)!!.estado.porConfirmar)
    }

    private fun cerradaPorOtro(id: String, contado: Double) = """
        {"id":"$id","venueId":"$VENUE_ID","deviceName":"Otra caja","status":"CLOSED",
         "openedByStaffId":"staff-1","openedByName":"Ana Ruiz","openedAt":"${isoDe(haceMinutos(120))}","startingAmount":1000.00,
         "closedByStaffId":"staff-2","closedByName":"Otro","closedAt":"${isoDe(haceMinutos(5))}",
         "actualAmount":$contado,"overShort":0,"closingNote":null,"events":[]}
    """.trimIndent()

    /** Codex r1 #2: un 500 en «Intenta de nuevo» no borra lo que ya se sabía: la marca sigue sin guardar y la hoja lo sigue diciendo. */
    @Test
    fun `P1 un 500 al reintentar no da por guardada la marca que falta`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = AlmacenDelCierre()
        every { almacen.st.setDrawerClosedElsewhereJson(any(), any()) } answers {
            throw SecureStorage.NoSeGuardoEnDisco("drawerClosedElsewhere.$VENUE_ID")
        }
        val rutas = mutableMapOf("/cash-drawer/close" to yaCerrada(barra))
        val repo = repo(almacen, clienteDelCierre(mutableListOf()) { rutas }, dao)
        assertTrue(runCatching { repo.closeSession(barra, 480_000, null) }.exceptionOrNull() is CashDrawerRepository.CierreNoGuardado)

        rutas["/cash-drawer/close"] = 500 to """{"success":false}"""
        val error = runCatching { repo.closeSession(barra, 480_000, null) }.exceptionOrNull()

        assertTrue("sigue diciendo que no se guardó: $error", error is CashDrawerRepository.CierreNoGuardado)
        assertTrue(repo.tieneCierrePendiente(barra))
    }

    /** Codex r2 #2: un 403 al reintentar tampoco da por guardada la marca que falta. */
    @Test
    fun `P1 un 403 al reintentar no da por guardada la marca que falta`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = AlmacenDelCierre()
        every { almacen.st.setDrawerClosedElsewhereJson(any(), any()) } answers {
            throw SecureStorage.NoSeGuardoEnDisco("drawerClosedElsewhere.$VENUE_ID")
        }
        val rutas = mutableMapOf("/cash-drawer/close" to yaCerrada(barra))
        val repo = repo(almacen, clienteDelCierre(mutableListOf()) { rutas }, dao)
        assertTrue(runCatching { repo.closeSession(barra, 480_000, null) }.exceptionOrNull() is CashDrawerRepository.CierreNoGuardado)

        rutas["/cash-drawer/close"] = 403 to """{"success":false,"message":"Sin permiso"}"""
        val error = runCatching { repo.closeSession(barra, 480_000, null) }.exceptionOrNull()

        assertTrue("sigue diciendo que no se guardó: $error", error is CashDrawerRepository.CierreNoGuardado)
        assertFalse(repo.laCerroOtroAparato(barra))
    }

    /**
     * Codex r1 #3: el 200 corto llega, su marca no se guarda y la hoja queda en «Intenta de nuevo». La sincronización termina ese
     * cierre antes del siguiente toque. El toque da el desenlace (un cierre bueno) sin mandar otro cierre con otra llave.
     */
    @Test
    fun `P1 si la sincronizacion termina el cierre el toque no manda otro con otra llave`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = AlmacenDelCierre()
        var discoMalo = true
        every { almacen.st.setDrawerCortesPorVerificarJson(any(), any()) } answers {
            if (discoMalo) throw SecureStorage.NoSeGuardoEnDisco("drawerCortesPorVerificar.$VENUE_ID")
            almacen.porVerificar = secondArg()
        }
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(almacen, clienteDelCierre(llamadas) { mapOf("/cash-drawer/close" to reintentoCorto(barra)) }, dao)
        assertTrue(runCatching { repo.closeSession(barra, 480_000, null) }.exceptionOrNull() is CashDrawerRepository.CierreNoGuardado)

        discoMalo = false
        repo.reproducirPendientes() // la sincronización gana
        assertFalse(repo.tieneCierrePendiente(barra))

        val cerrada = repo.closeSession(barra, 480_000, null)

        assertEquals(barra, cerrada?.caja?.id)
        assertFalse("un cierre bueno, no «la cerró otro aparato»", cerrada!!.laCerroOtroAparato)
        assertEquals("todos los envíos con la misma llave", 1, cierres(llamadas).map { llaveDe(it.body) }.toSet().size)
        assertEquals("nada nuevo en la cola", 0, almacen.laCola().size)
    }

    /**
     * Codex r1 #5 y r2 #5: el 409 deja la marca sin guardar; en medio, el historial trae el corte OFICIAL. El reintento del 409
     * corrige otra vez la fila, pero pide el historial al terminar la corrida: al final queda el conteo oficial.
     */
    @Test
    fun `P1 el reintento del 409 no borra el corte oficial que ya trajo el historial`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = AlmacenDelCierre()
        var discoMalo = true
        every { almacen.st.setDrawerClosedElsewhereJson(any(), any()) } answers {
            if (discoMalo) throw SecureStorage.NoSeGuardoEnDisco("drawerClosedElsewhere.$VENUE_ID")
            almacen.yaCerradas = secondArg()
        }
        val rutas = mutableMapOf("/cash-drawer/close" to yaCerrada(barra), "/cash-drawer/current" to (503 to ""))
        val repo = repo(almacen, clienteDelCierre(mutableListOf()) { rutas }, dao)
        assertTrue(runCatching { repo.closeSession(barra, 480_000, null) }.exceptionOrNull() is CashDrawerRepository.CierreNoGuardado)

        rutas["/cash-drawer/history"] = 200 to """{"success":true,"sessions":[${cerradaPorOtro(barra, 4750.00)}]}"""
        repo.syncFromApi()
        assertEquals("el historial trajo el corte oficial", 475_000, dao.getSession(barra)?.actualAmountCents)

        discoMalo = false
        repo.reproducirPendientes()

        assertFalse(repo.tieneCierrePendiente(barra))
        assertTrue(repo.laCerroOtroAparato(barra))
        assertEquals("el conteo oficial sigue ahí", 475_000, dao.getSession(barra)?.actualAmountCents)
    }

    private fun llaveDe(cuerpo: String) = Regex("\"localId\":\"([^\"]+)\"").find(cuerpo)?.groupValues?.get(1)
}
