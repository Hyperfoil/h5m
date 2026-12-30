package io.hyperfoil.tools.h5m.rest;

import java.util.Set;

import io.hyperfoil.tools.h5m.api.ReservedNamespace;
import io.hyperfoil.tools.h5m.api.Upload;
import io.hyperfoil.tools.h5m.api.svc.UploadServiceInterface;
import io.hyperfoil.tools.h5m.svc.AuthorizationService;
import io.quarkus.security.Authenticated;
import jakarta.annotation.security.PermitAll;
import jakarta.inject.Inject;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

/**
 * Upload metadata: provenance, tags and the user comment.
 * <p>
 * The {@code id} is the root value ID, the same {@code uploadId} returned by
 * {@code POST /folder/{id}/upload}. Reading is open to anyone who can see the data;
 * annotating needs membership of the folder's team. Every annotation returns the
 * updated upload.
 */
@Path("/upload")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Upload", description = "Annotate uploaded runs with tags and a comment")
public class UploadResource {

    private static final String RESERVED_TAG_MESSAGE = "tags starting with '" + ReservedNamespace.RESERVED_PREFIX + "' are reserved for internal use";

    @Inject
    UploadServiceInterface uploadService;

    @Inject
    AuthorizationService authorizationService;

    @GET
    @Path("{id}")
    @PermitAll
    @Operation(description = "Get an upload with its provenance, tags and comment")
    public Upload get(@PathParam("id") long id) {
        return uploadService.get(id);
    }

    @POST
    @Path("{id}/tag")
    @Consumes(MediaType.APPLICATION_JSON)
    @Authenticated
    @Operation(description = "Add tags to an upload; idempotent")
    public Upload addTags(@PathParam("id") long id,
            @NotNull Set<@NotEmpty @Pattern(regexp = ReservedNamespace.ALLOWED_NAME_PATTERN, message = RESERVED_TAG_MESSAGE) String> tags) {
        authorizationService.requireUploadModify(id);
        return uploadService.addTags(id, tags);
    }

    @PUT
    @Path("{id}/tag")
    @Consumes(MediaType.APPLICATION_JSON)
    @Authenticated
    @Operation(description = "Replace the tags on an upload")
    public Upload setTags(@PathParam("id") long id,
            @NotNull Set<@NotEmpty @Pattern(regexp = ReservedNamespace.ALLOWED_NAME_PATTERN, message = RESERVED_TAG_MESSAGE) String> tags) {
        authorizationService.requireUploadModify(id);
        return uploadService.setTags(id, tags);
    }

    /**
     * The tag goes in a query parameter rather than a path segment: it is free-form user
     * text and may contain a '/', which a path segment cannot carry.
     */
    @DELETE
    @Path("{id}/tag")
    @Authenticated
    @Operation(description = "Remove a tag from an upload")
    public Upload removeTag(@PathParam("id") long id, @QueryParam("tag") @NotEmpty String tag) {
        authorizationService.requireUploadModify(id);
        return uploadService.removeTag(id, tag);
    }

    @PUT
    @Path("{id}/comment")
    @Consumes(MediaType.TEXT_PLAIN)
    @Authenticated
    @Operation(description = "Set the comment on an upload")
    public Upload setComment(@PathParam("id") long id, @NotEmpty String comment) {
        authorizationService.requireUploadModify(id);
        return uploadService.setComment(id, comment);
    }

    @DELETE
    @Path("{id}/comment")
    @Authenticated
    @Operation(description = "Clear the comment on an upload")
    public Upload clearComment(@PathParam("id") long id) {
        authorizationService.requireUploadModify(id);
        return uploadService.setComment(id, null);
    }
}
