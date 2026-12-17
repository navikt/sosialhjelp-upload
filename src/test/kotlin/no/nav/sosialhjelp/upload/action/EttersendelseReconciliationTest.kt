package no.nav.sosialhjelp.upload.action

import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import no.nav.sosialhjelp.api.fiks.DigisosSak
import no.nav.sosialhjelp.upload.action.fiks.FiksClient
import no.nav.sosialhjelp.upload.action.fiks.MellomlagringClient
import no.nav.sosialhjelp.upload.action.fiks.MellomlagringFilInfo
import no.nav.sosialhjelp.upload.action.kryptering.EncryptionService
import no.nav.sosialhjelp.upload.database.SubmissionQueries
import no.nav.sosialhjelp.upload.database.notify.SubmissionNotificationService
import no.nav.sosialhjelp.upload.upload.Status
import no.nav.sosialhjelp.upload.upload.Upload
import no.nav.sosialhjelp.upload.upload.UploadRepository
import org.jooq.Configuration
import org.jooq.DSLContext
import org.jooq.TransactionalCallable
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EttersendelseReconciliationTest {
    private val navEksternRefId = "nav-ref-0001"
    private val fiksDigisosId = UUID.randomUUID().toString()
    private val submissionId = UUID.randomUUID()
    private val personIdent = "12345678901"

    private fun createService(
        uploads: List<Upload>,
        mellomlagringClient: MellomlagringClient,
        meterRegistry: SimpleMeterRegistry = SimpleMeterRegistry(),
    ): EttersendelseService {
        val fiksClient = mockk<FiksClient>()
        val sak = mockk<DigisosSak> { every { kommunenummer } returns "0301" }
        val okResponse = mockk<HttpResponse> { every { status } returns HttpStatusCode.OK }
        coEvery { fiksClient.getSak(fiksDigisosId, any()) } returns sak
        coEvery { fiksClient.uploadEttersendelse(any(), any(), any(), any(), any(), any()) } returns okResponse

        val txConfig = mockk<Configuration>()
        val dsl = mockk<DSLContext>()
        every { dsl.transactionResult(any<TransactionalCallable<Any>>()) } answers {
            firstArg<TransactionalCallable<Any>>().run(txConfig)
        }

        val ettersendelseQueries = mockk<EttersendelseSubmissionQueries>()
        every { ettersendelseQueries.getNavEksternRefId(txConfig, submissionId, personIdent) } returns navEksternRefId

        val uploadRepository = mockk<UploadRepository>()
        every { uploadRepository.getUploads(txConfig, submissionId) } returns uploads

        val submissionQueries = mockk<SubmissionQueries>()
        every { submissionQueries.cleanup(txConfig, submissionId) } returns 1

        val encryptionService = mockk<EncryptionService>()
        coEvery { encryptionService.encryptBytes(any()) } answers { firstArg() }

        return EttersendelseService(
            fiksClient = fiksClient,
            dsl = dsl,
            ettersendelseSubmissionQueries = ettersendelseQueries,
            submissionQueries = submissionQueries,
            notificationService = mockk<SubmissionNotificationService>(relaxed = true),
            meterRegistry = meterRegistry,
            uploadRepository = uploadRepository,
            mellomlagringClient = mellomlagringClient,
            encryptionService = encryptionService,
        )
    }

    @Test
    fun `deletes unlisted orphaned files from mellomlagring before submitting to Fiks`() =
        runTest {
            val knownFilId = UUID.randomUUID()
            val orphanFilId = UUID.randomUUID()
            val pdfFilId = UUID.randomUUID()
            val uploads =
                listOf(
                    Upload(
                        id = UUID.randomUUID(),
                        originalFilename = "kvittering.pdf",
                        errors = emptyList(),
                        filId = knownFilId,
                        navEksternRefId = navEksternRefId,
                        mellomlagringFilnavn = "kvittering-1234.pdf",
                        fileSize = 100L,
                        mellomlagringStorrelse = 100L,
                        status = Status.COMPLETE,
                        sha512 = "abc123",
                    ),
                )

            val mellomlagringClient = mockk<MellomlagringClient>(relaxed = true)
            coEvery { mellomlagringClient.listFiles(navEksternRefId) } returns
                listOf(
                    MellomlagringFilInfo("kvittering-1234.pdf", knownFilId.toString(), 100, "application/pdf"),
                    MellomlagringFilInfo("orphan-9999.pdf", orphanFilId.toString(), 200, "application/pdf"),
                    MellomlagringFilInfo("ettersendelse.pdf", pdfFilId.toString(), 50, "application/pdf"),
                )
            val meterRegistry = SimpleMeterRegistry()
            val service = createService(uploads, mellomlagringClient, meterRegistry)

            val submitted =
                service.upload(
                    metadata = Metadata(type = "dokumentasjon", tilleggsinfo = "kvittering"),
                    fiksDigisosId = fiksDigisosId,
                    token = "token",
                    submissionId = submissionId,
                    personIdent = personIdent,
                )

            assertTrue(submitted)
            coVerify(exactly = 1) { mellomlagringClient.deleteFile(navEksternRefId, orphanFilId, false) }
            coVerify(exactly = 0) { mellomlagringClient.deleteFile(navEksternRefId, knownFilId, any()) }
            coVerify(exactly = 0) { mellomlagringClient.deleteFile(navEksternRefId, pdfFilId, any()) }
            assertEquals(1.0, meterRegistry.counter("mellomlagring.orphan_reconciled").count())
        }

    @Test
    fun `skips orphan reconciliation when another upload is still processing`() =
        runTest {
            val knownFilId = UUID.randomUUID()
            val uploads =
                listOf(
                    Upload(
                        id = UUID.randomUUID(),
                        originalFilename = "kvittering.pdf",
                        errors = emptyList(),
                        filId = knownFilId,
                        navEksternRefId = navEksternRefId,
                        mellomlagringFilnavn = "kvittering-1234.pdf",
                        fileSize = 100L,
                        mellomlagringStorrelse = 100L,
                        status = Status.COMPLETE,
                        sha512 = "abc123",
                    ),
                    Upload(
                        id = UUID.randomUUID(),
                        originalFilename = "still-scanning.pdf",
                        errors = emptyList(),
                        filId = null,
                        navEksternRefId = navEksternRefId,
                        mellomlagringFilnavn = null,
                        fileSize = 100L,
                        mellomlagringStorrelse = null,
                        status = Status.PROCESSING,
                        sha512 = null,
                    ),
                )

            val mellomlagringClient = mockk<MellomlagringClient>(relaxed = true)
            val service = createService(uploads, mellomlagringClient)

            val submitted =
                service.upload(
                    metadata = Metadata(type = "dokumentasjon", tilleggsinfo = "kvittering"),
                    fiksDigisosId = fiksDigisosId,
                    token = "token",
                    submissionId = submissionId,
                    personIdent = personIdent,
                )

            assertTrue(submitted)
            coVerify(exactly = 0) { mellomlagringClient.listFiles(navEksternRefId) }
            coVerify(exactly = 0) { mellomlagringClient.deleteFile(navEksternRefId, any(), any()) }
        }
}
