package io.hyperfoil.tools.h5m.api;

import java.time.LocalDateTime;
import java.util.List;

import org.eclipse.microprofile.openapi.annotations.media.Schema;

/**
 * An upload: the user-facing view of a root value, carrying its provenance and the
 * annotations a user has put on it.
 * <p>
 * The ID is the root value ID, the same {@code uploadId} returned by
 * {@code POST /folder/{id}/upload} and tracked by {@code /processing/upload/{id}}.
 */
@Schema(description = "An uploaded run, with its provenance and user annotations")
public record Upload(
        @Schema(description = "Upload ID; the same value as the root value ID") Long id,
        @Schema(description = "The folder this upload belongs to") Long folderId,
        @Schema(description = "Username that performed the upload; null when anonymous or system-created") String uploadedBy,
        @Schema(description = "When the upload was received") LocalDateTime uploadedAt,
        @Schema(description = "How the upload arrived") UploadSource source,
        @Schema(description = "The file name or URL the upload came from; null for raw bodies") String sourceRef,
        @Schema(description = "Size of the uploaded payload in bytes; null when unknown") Long size,
        @Schema(description = "Tags attached to this upload") List<String> tags,
        @Schema(description = "Free-form user comment on this upload; null when unset") String comment) {
}
