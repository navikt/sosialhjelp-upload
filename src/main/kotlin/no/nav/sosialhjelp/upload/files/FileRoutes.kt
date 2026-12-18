@file:Suppress("ReturnCount")

package no.nav.sosialhjelp.upload.files

import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.request.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import no.nav.sosialhjelp.upload.common.toUploadMetadata
import no.nav.sosialhjelp.upload.status.dto.toDto

@Suppress("CyclomaticComplexMethod")
fun Route.configureFileRoutes() {
    post {
        val fileUploadService: FileUploadService by call.application.dependencies
        val personident =
            call.principal<JWTPrincipal>()?.subject ?: return@post call.respond(HttpStatusCode.Unauthorized)
        val token =
            call.request.header("Authorization")?.removePrefix("Bearer ")
                ?: return@post call.respond(HttpStatusCode.Unauthorized)

        val declared = call.request.header("Content-Length")?.toLongOrNull()
        if (declared != null && declared > MAX_BODY) return@post tooLarge()

        val parsed =
            when (val result = parseMultipart()) {
                is MultipartResult.Ok -> result
                MultipartResult.TooLarge -> return@post tooLarge()
                MultipartResult.MultipleFiles ->
                    return@post call.respondText("Kun én fil per forespørsel", status = HttpStatusCode.BadRequest)
                MultipartResult.MissingFile ->
                    return@post call.respondText("Mangler filen", status = HttpStatusCode.BadRequest)
                MultipartResult.Malformed ->
                    return@post call.respondText("Ugyldig multipart", status = HttpStatusCode.BadRequest)
            }
        val metadata =
            (parsed.fields + ("filename" to parsed.filename)).toUploadMetadata().getOrElse {
                return@post call.respondText(it.message ?: "Ugyldig forespørsel", status = HttpStatusCode.BadRequest)
            }
        val correlationId =
            metadata.correlationId
                ?: return@post call.respondText("Mangler correlationId", status = HttpStatusCode.BadRequest)

        when (val result = fileUploadService.upload(metadata, correlationId, parsed.data, personident, token)) {
            is FileUploadResult.Stored -> {
                val dto = result.upload.toDto() ?: error("Stored upload has no id")
                call.respond(
                    if (result.replay) HttpStatusCode.OK else HttpStatusCode.Created,
                    FileUploadResponse(dto, result.submissionId.toString()),
                )
            }
            is FileUploadResult.Rejected ->
                call.respond(HttpStatusCode.UnprocessableEntity, FileValidationResponse(result.codes))
            is FileUploadResult.Failed ->
                call.respond(HttpStatusCode.BadGateway, FileFailedResponse(result.stage.name))
            FileUploadResult.Forbidden -> call.respond(HttpStatusCode.Forbidden)
        }
    }

    route("/{id}") {
        verifyUploadOwnership()
        delete {
            val fileUploadService: FileUploadService by call.application.dependencies
            fileUploadService.delete(call.attributes[VerifiedUploadId])
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

suspend fun RoutingContext.tooLarge() =
    call.respondText("For stor forespørsel", status = HttpStatusCode.PayloadTooLarge)
