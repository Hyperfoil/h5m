package io.hyperfoil.tools.h5m.api.svc;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.hyperfoil.tools.h5m.api.Upload;

/**
 * Upload metadata: provenance, tags and the user comment.
 * <p>
 * An upload ID is a root value ID. Every root value has exactly one upload record,
 * created alongside it by {@link ValueServiceInterface#createRootValue}. Mutations
 * return the whole upload, so a caller never has to read it back.
 * <p>
 * Every method throws {@link jakarta.ws.rs.NotFoundException} for an unknown upload,
 * and {@link jakarta.ws.rs.BadRequestException} for a blank or over-long tag.
 */
public interface UploadServiceInterface {

    /** Reads an upload with its provenance, tags and comment. */
    Upload get(long uploadId);

    /** Adds tags to an upload, leaving any already present alone. */
    Upload addTags(long uploadId, Set<String> tags);

    /** Replaces the whole tag set of an upload. */
    Upload setTags(long uploadId, Set<String> tags);

    /** Removes a tag from an upload. A tag that is not there is not an error. */
    Upload removeTag(long uploadId, String tag);

    /** Sets the free-form comment on an upload; a null or blank body clears it. */
    Upload setComment(long uploadId, String comment);

    /** The distinct tags in use by the uploads in a folder, sorted. */
    List<String> distinctTags(long folderId);

    /**
     * The IDs of the uploads in a folder carrying a tag, ascending. Backs filtering a
     * folder down to one tag, and the candidate selection a retention policy needs.
     */
    List<Long> uploadIdsWithTag(long folderId, String tag);

    /**
     * Tags for many uploads at once, for callers that would otherwise read them one by
     * one. Uploads without tags are absent from the result.
     */
    Map<Long, List<String>> tagsByUpload(Collection<Long> uploadIds);
}
