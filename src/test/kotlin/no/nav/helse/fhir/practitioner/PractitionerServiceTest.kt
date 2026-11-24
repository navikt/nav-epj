package no.nav.helse.fhir.practitioner

import io.mockk.coEvery
import io.mockk.mockk
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import no.nav.helse.ehr.practitioner.Practitioner
import no.nav.helse.ehr.practitioner.PractitionerHpr
import no.nav.helse.ehr.practitioner.PractitionerService as EhrPractitionerService
import org.junit.Test

class PractitionerServiceTest {
    private val ehrService = mockk<EhrPractitionerService>()
    private val service = PractitionerService(ehrService)

    private fun nameOf(storedName: String): String? {
        val hpr = PractitionerHpr("123456")
        coEvery { ehrService.getPractitioner(hpr) } returns Practitioner(hpr, storedName, "Lege")
        val practitioner = runBlocking { service.getPractitioner(PractitionerId(hpr.value)) }
        val name = practitioner!!.name.single()
        assertEquals(null, name.family)
        assertEquals(emptyList(), name.given)
        return name.text?.value
    }

    @Test
    fun `stored name is exposed as the full text without guessing given and family parts`() {
        assertEquals("Kari", nameOf("Kari"))
        assertEquals("Kari Anne Nordmann", nameOf("Kari Anne Nordmann"))
    }
}
