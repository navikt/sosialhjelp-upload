package no.nav.sosialhjelp.upload.upload

import no.nav.sosialhjelp.upload.database.generated.tables.references.SUBMISSION
import no.nav.sosialhjelp.upload.database.generated.tables.references.UPLOAD
import org.jooq.Configuration
import org.jooq.impl.DSL
import java.time.OffsetDateTime
import java.util.UUID

/**
 * DB queries for the submission cleanup job: finding stale submissions to clean up.
 */
class StaleSubmissionQueries {
    data class StaleSubmission(
        val id: UUID,
        val navEksternRefId: String,
        val kategori: String?,
    )

    /**
     * Returns submissions that have opted in to automatic cleanup, whose uploads have all reached
     * a terminal state (not PENDING or PROCESSING) and whose last upload activity was before
     * [cutoff]. Submissions without uploads are considered idle since their creation.
     *
     * Submissions with `automatic_cleanup = false` are never returned. Those are owned by another
     * service (søknadsflyten: sosialhjelp-soknad-api) which decides when they may be deleted.
     */
    fun getStaleSubmissions(
        tx: Configuration,
        cutoff: OffsetDateTime,
    ): List<StaleSubmission> =
        tx
            .dsl()
            .select(SUBMISSION.ID, SUBMISSION.NAV_EKSTERN_REF_ID, SUBMISSION.KATEGORI)
            .from(SUBMISSION)
            .leftJoin(UPLOAD)
            .on(UPLOAD.SUBMISSION_ID.eq(SUBMISSION.ID))
            .where(SUBMISSION.AUTOMATIC_CLEANUP.isTrue)
            .groupBy(SUBMISSION.ID, SUBMISSION.NAV_EKSTERN_REF_ID, SUBMISSION.KATEGORI, SUBMISSION.CREATED_AT)
            .having(
                DSL
                    .coalesce(DSL.max(UPLOAD.UPDATED_AT), SUBMISSION.CREATED_AT)
                    .lt(cutoff)
                    .and(
                        DSL
                            .count(UPLOAD.ID)
                            .filterWhere(
                                UPLOAD.PROCESSING_STATUS.`in`("PENDING", "PROCESSING"),
                            ).eq(0),
                    ),
            ).fetch()
            .map {
                StaleSubmission(
                    it[SUBMISSION.ID]!!,
                    it[SUBMISSION.NAV_EKSTERN_REF_ID]!!,
                    it[SUBMISSION.KATEGORI],
                )
            }
}
