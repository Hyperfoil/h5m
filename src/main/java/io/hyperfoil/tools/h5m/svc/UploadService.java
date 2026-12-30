package io.hyperfoil.tools.h5m.svc;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import io.hyperfoil.tools.h5m.api.Upload;
import io.hyperfoil.tools.h5m.api.UploadSource;
import io.hyperfoil.tools.h5m.api.svc.UploadServiceInterface;
import io.hyperfoil.tools.h5m.entity.UploadEntity;
import io.hyperfoil.tools.h5m.entity.ValueEntity;
import io.hyperfoil.tools.h5m.entity.mapper.ApiMapper;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Tuple;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.NotFoundException;

/**
 * Upload metadata: provenance captured at ingestion, plus the tags and comment a user puts on an upload afterwards.
 */
@ApplicationScoped
public class UploadService implements UploadServiceInterface {

    @Inject
    EntityManager em;

    @Inject
    ApiMapper apiMapper;

    @Inject
    SecurityIdentity identity;

    @Inject
    WorkService workService;

    /**
     * Creates the upload record for a freshly persisted root value. Joins the transaction
     * {@code ValueService.createRootValue} opens, so an upload and its root value are
     * committed together or not at all.
     */
    @Transactional
    public UploadEntity createFor(ValueEntity value, long folderId, UploadSource source, String sourceRef, Long size) {
        UploadEntity upload = new UploadEntity(value, folderId, currentUser(), source, sourceRef, size);
        upload.persist();
        return upload;
    }

    @Override
    @Transactional
    public Upload get(long uploadId) {
        return apiMapper.toUpload(require(uploadId));
    }

    @Override
    public Upload addTags(long uploadId, Set<String> tags) {
        Set<String> wanted = normalizeAll(tags);
        return annotate(uploadId, upload -> upload.tags.addAll(wanted));
    }

    @Override
    public Upload setTags(long uploadId, Set<String> tags) {
        Set<String> wanted = normalizeAll(tags);
        return annotate(uploadId, upload -> {
            // Mutated in place rather than replaced, so Hibernate diffs the collection and writes only the rows that changed.
            upload.tags.retainAll(wanted);
            upload.tags.addAll(wanted);
        });
    }

    @Override
    public Upload removeTag(long uploadId, String tag) {
        String wanted = normalize(tag);
        return annotate(uploadId, upload -> upload.tags.remove(wanted));
    }

    @Override
    public Upload setComment(long uploadId, String comment) {
        String text = comment == null || comment.isBlank() ? null : comment.strip();
        return annotate(uploadId, upload -> upload.comment = text);
    }

    @Override
    @Transactional
    public List<String> distinctTags(long folderId) {
        return em.createQuery("""
                        SELECT DISTINCT tag FROM upload u JOIN u.tags tag
                        WHERE u.folderId = :folderId
                        ORDER BY tag
                        """, String.class)
                .setParameter("folderId", folderId)
                .getResultList();
    }

    @Override
    @Transactional
    public List<Long> uploadIdsWithTag(long folderId, String tag) {
        return em.createQuery("""
                        SELECT u.id FROM upload u JOIN u.tags tag
                        WHERE u.folderId = :folderId AND tag = :tag
                        ORDER BY u.id
                        """, Long.class)
                .setParameter("folderId", folderId)
                .setParameter("tag", normalize(tag))
                .getResultList();
    }

    @Override
    @Transactional
    public Map<Long, List<String>> tagsByUpload(Collection<Long> uploadIds) {
        if (uploadIds == null || uploadIds.isEmpty()) {
            return Map.of();
        }
        // One query grouped in Java, the same shape as ValueService.valuesByRoot: a chart
        // asks for every root at once, and per-upload lazy loading would be N+1.
        List<Tuple> rows = em.createQuery("""
                        SELECT u.id, tag FROM upload u JOIN u.tags tag
                        WHERE u.id IN (:ids)
                        ORDER BY tag
                        """, Tuple.class)
                .setParameter("ids", uploadIds)
                .getResultList();
        Map<Long, List<String>> byUpload = new HashMap<>();
        for (Tuple row : rows) {
            byUpload.computeIfAbsent(row.get(0, Long.class), _ -> new ArrayList<>()).add(row.get(1, String.class));
        }
        return byUpload;
    }

    /**
     * Applies a change to an upload and returns the result. Callers normalize their input
     * first, so a retried transaction never redoes the validation.
     * <p>
     * Annotating goes through {@link WorkService#callInNewTransaction}: a user can tag an
     * upload while the work queue is still calculating values for it, and SQLite takes one
     * writer at a time, so the write needs the same retry every other writer here gets.
     */
    private Upload annotate(long uploadId, Consumer<UploadEntity> change) {
        return workService.callInNewTransaction(() -> {
            UploadEntity upload = require(uploadId);
            change.accept(upload);
            return apiMapper.toUpload(upload);
        });
    }

    /** @throws NotFoundException if the upload does not exist */
    private static UploadEntity require(long uploadId) {
        UploadEntity upload = UploadEntity.findById(uploadId);
        if (upload == null) {
            throw new NotFoundException("Upload not found: " + uploadId);
        }
        return upload;
    }

    /**
     * Normalizes a batch of tags, rejecting the batch if any one of them is invalid.
     * Re-collected to a set because trimming can make two distinct inputs equal.
     */
    private static Set<String> normalizeAll(Set<String> tags) {
        return tags == null ? Set.of() : tags.stream().map(UploadService::normalize).collect(Collectors.toSet());
    }

    /** @throws BadRequestException if the tag is blank or longer than {@link UploadEntity#MAX_TAG_LENGTH} */
    private static String normalize(String tag) {
        if (tag == null || tag.isBlank()) {
            throw new BadRequestException("A tag cannot be blank");
        }
        String normalized = tag.strip();
        if (normalized.length() > UploadEntity.MAX_TAG_LENGTH) {
            throw new BadRequestException("Tag exceeds " + UploadEntity.MAX_TAG_LENGTH + " characters: " + normalized);
        }
        return normalized;
    }

    /**
     * The authenticated principal, or null.
     * <p>
     * Uploads also arrive from the CLI and from crash-recovery background threads, where
     * there is no request context for {@link SecurityIdentity} to resolve against.
     * Provenance is best-effort: an unresolvable identity means an unattributed upload
     * rather than a failed one.
     */
    private String currentUser() {
        try {
            return identity.isAnonymous() || identity.getPrincipal() == null
                    ? null
                    : identity.getPrincipal().getName();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
