package io.hyperfoil.tools.h5m.api.svc;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.h5m.api.PageResponse;
import io.hyperfoil.tools.h5m.api.View;

import java.util.List;

/**
 * Service interface for managing Views.
 */
public interface ViewServiceInterface {

    /**
     * Lists all views for a folder.
     *
     * @param folderId The folder ID.
     * @return A list of views for the folder.
     */
    List<View> getViews(long folderId);

    /**
     * Gets a single view by ID.
     *
     * @param viewId The view ID.
     * @return The view, or null if not found.
     */
    View getView(Long viewId);

    /**
     * Creates a new view for a folder.
     *
     * @param folderId The folder ID.
     * @param view The view to create.
     * @return The created view with generated ID.
     */
    View createView(long folderId, View view);

    /**
     * Updates an existing view.
     *
     * @param viewId The view ID.
     * @param view The updated view data.
     * @return The updated view.
     */
    View updateView(Long viewId, View view);

    /**
     * Deletes a view. System views (names in the reserved namespace, e.g. the default view) cannot be deleted.
     *
     * @param viewId The view ID.
     */
    void deleteView(Long viewId);

    /**
     * Gets the filtered pivoted data for a view.
     * Returns one row per upload with only the nodes referenced by the view's components.
     *
     * @param folderId The folder ID.
     * @param viewId The view ID.
     * @return A list of JSON objects, one per upload.
     */
    List<JqValue> getViewData(long folderId, Long viewId);

    /**
     * Gets one page of the filtered pivoted data for a view.
     * Rows are one per upload, ordered by upload (root value) id ascending.
     *
     * @param folderId The folder ID.
     * @param viewId The view ID.
     * @param page Zero-based page index.
     * @param size Number of rows per page.
     * @return The requested page. A page beyond the last one has empty items and a correct total.
     */
    PageResponse<JqValue> getViewData(long folderId, Long viewId, int page, int size);
}
