package io.hyperfoil.tools.h5m.rest;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.h5m.api.PageResponse;
import io.hyperfoil.tools.h5m.api.View;
import io.hyperfoil.tools.h5m.api.svc.ViewServiceInterface;
import io.hyperfoil.tools.h5m.svc.AuthorizationService;
import io.quarkus.security.Authenticated;
import jakarta.annotation.security.PermitAll;
import jakarta.inject.Inject;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.util.List;

@Path("/folder/{folderId}/view")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "View", description = "Manage views for folder data presentation")
public class ViewResource {

    @Inject
    ViewServiceInterface viewService;

    @Inject
    AuthorizationService authorizationService;

    @GET
    @Path("/")
    @PermitAll
    @Operation(description = "List all views for a folder")
    public List<View> getViews(@PathParam("folderId") long folderId) {
        return viewService.getViews(folderId);
    }

    @GET
    @Path("/{viewId}")
    @PermitAll
    @Operation(description = "Get a view definition")
    public View getView(@PathParam("folderId") long folderId, @PathParam("viewId") Long viewId) {
        return viewService.getView(viewId);
    }

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Authenticated
    @Operation(description = "Create a new view for a folder")
    public View createView(@PathParam("folderId") long folderId, @Valid @NotNull View view) {
        authorizationService.requireFolderModify(folderId);
        return viewService.createView(folderId, view);
    }

    @PUT
    @Path("/{viewId}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Authenticated
    @Operation(description = "Update a view")
    public View updateView(@PathParam("folderId") long folderId, @PathParam("viewId") Long viewId, @Valid @NotNull View view) {
        authorizationService.requireFolderModify(folderId);
        return viewService.updateView(viewId, view);
    }

    @DELETE
    @Path("/{viewId}")
    @Authenticated
    @Operation(description = "Delete a view (cannot delete system views in the reserved namespace)")
    public void deleteView(@PathParam("folderId") long folderId, @PathParam("viewId") Long viewId) {
        authorizationService.requireFolderModify(folderId);
        viewService.deleteView(viewId);
    }

    @GET
    @Path("/{viewId}/data")
    @PermitAll
    @Operation(description = "Get one page of filtered pivoted data for a view, one row per upload ordered by upload id ascending")
    public PageResponse<JqValue> getViewData(
            @PathParam("folderId") long folderId,
            @PathParam("viewId") Long viewId,
            @QueryParam("page") @DefaultValue("0") @Min(0) @Parameter(description = "Zero-based page index") int page,
            @QueryParam("size") @DefaultValue("10") @Min(1) @Max(100) @Parameter(description = "Rows per page (1-100)") int size) {
        return viewService.getViewData(folderId, viewId, page, size);
    }
}
