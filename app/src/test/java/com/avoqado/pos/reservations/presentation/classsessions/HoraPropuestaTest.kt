package com.avoqado.pos.reservations.presentation.classsessions

import androidx.lifecycle.SavedStateHandle
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.reservations.data.ClassSessionRepository
import com.avoqado.pos.reservations.data.model.CreateClassSessionRequest
import com.avoqado.pos.reservations.domain.horaPropuesta
import com.avoqado.pos.reservations.domain.primeraHoraDelCalendario
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * hz:94a235df:D21: el «+» proponía la hora de ese minuto, y al tocar «Crear» un minuto después ya era pasado.
 * Ahora propone la siguiente hora en punto, como Square.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HoraPropuestaTest {

    @Before fun prepara() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun limpia() = Dispatchers.resetMain()

    private val dia = LocalDate.of(2026, 12, 24)
    private fun enMexico(instante: String) = VenueTimeZone.at(Instant.parse(instante), "America/Mexico_City")

    @Test fun `propone la siguiente hora en punto`() {
        // 20:50 en México
        assertEquals(dia to LocalTime.of(21, 0), horaPropuesta(dia, enMexico("2026-12-25T02:50:00Z")))
    }

    @Test fun `justo en punto propone la siguiente, no la que ya empezo`() {
        assertEquals(dia to LocalTime.of(15, 0), horaPropuesta(dia, enMexico("2026-12-24T20:00:00Z")))
    }

    @Test fun `a las 23_50 de hoy pasa a manana`() {
        assertEquals(dia.plusDays(1) to LocalTime.MIDNIGHT, horaPropuesta(dia, enMexico("2026-12-25T05:50:00Z")))
    }

    @Test fun `si eligio otro dia se queda en ese dia`() {
        val otro = dia.plusDays(10)
        assertEquals(otro to LocalTime.of(21, 0), horaPropuesta(otro, enMexico("2026-12-25T02:50:00Z")))
        assertEquals(otro to LocalTime.MIDNIGHT, horaPropuesta(otro, enMexico("2026-12-25T05:50:00Z")))
    }

    @Test fun `manda la hora del negocio, no la del aparato`() {
        // El mismo instante: 23:50 del 24 en México, 21:50 del 24 en Tijuana.
        val enTijuana = VenueTimeZone.at(Instant.parse("2026-12-25T05:50:00Z"), "America/Tijuana")
        assertEquals(dia to LocalTime.of(22, 0), horaPropuesta(dia, enTijuana))
    }

    @Test fun `el calendario empieza antes de las 6 si algo empieza antes`() {
        // 05:00 y 09:00 de México.
        assertEquals(5, primeraHoraDelCalendario(listOf(enMexico("2026-12-24T15:00:00Z"), enMexico("2026-12-24T11:00:00Z"))))
        assertEquals(6, primeraHoraDelCalendario(listOf(enMexico("2026-12-24T15:00:00Z"))))
        assertEquals(6, primeraHoraDelCalendario(emptyList()))
    }

    private var pedida: CreateClassSessionRequest? = null

    /** El formulario a las 23:00 con un producto elegido; [ajusta] cambia el borrador antes de «Crear». */
    private fun crearALas23(
        toca: (CreateClassSessionViewModel) -> Unit = {},
        ajusta: (CreateClassSessionDraft) -> CreateClassSessionDraft = { it },
    ) {
        val clases = mockk<ClassSessionRepository> {
            coEvery { create(any()) } coAnswers {
                pedida = firstArg()
                Result.failure(Exception("basta con lo pedido"))
            }
        }
        val productos = mockk<ProductsRepository>(relaxed = true) { every { products } returns MutableStateFlow(emptyList()) }
        // Sin respuesta explícita, la corrutina del init truena y la excepción le cae a la siguiente prueba.
        val personal = mockk<StaffRepository> { coEvery { getActiveStaff() } returns Result.success(emptyList()) }
        val negocio = mockk<SecureStorage> { every { venueTimezone } returns "America/Mexico_City" }
        val vm = CreateClassSessionViewModel(
            clases, productos, personal, negocio,
            SavedStateHandle(mapOf("date" to "2099-01-15", "time" to "23:00")),
        )
        toca(vm)
        vm.update { ajusta(it.copy(productId = "p1")) }
        vm.submit()
    }

    /** hz:94a235df:D23: «Otra hora» deja escoger minutos; la clase dura lo mismo aunque antes cruzara la medianoche. */
    @Test fun `otra hora con minutos se manda tal cual y dura lo mismo`() {
        crearALas23(toca = { it.setStartTime(LocalTime.of(7, 30)) })

        // 07:30 a 08:30 de México.
        assertEquals("2099-01-15T13:30:00Z", pedida?.startsAt)
        assertEquals("2099-01-15T14:30:00Z", pedida?.endsAt)
    }

    @Test fun `una clase que termina despues de medianoche manda el fin al dia siguiente`() {
        crearALas23()

        // 23:00 y 00:00 de México (UTC−6).
        assertEquals("2099-01-16T05:00:00Z", pedida?.startsAt)
        assertEquals("2099-01-16T06:00:00Z", pedida?.endsAt)
    }

    @Test fun `sin duracion no se vuelve una clase de un dia entero`() {
        crearALas23(ajusta = { it.copy(endTime = it.startTime) })

        assertEquals(pedida?.startsAt, pedida?.endsAt)
    }
}
