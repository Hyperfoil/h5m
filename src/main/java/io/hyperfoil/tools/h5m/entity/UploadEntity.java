package io.hyperfoil.tools.h5m.entity;

import java.time.LocalDateTime;
import java.util.SortedSet;
import java.util.TreeSet;

import io.hyperfoil.tools.h5m.api.UploadSource;
import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.*;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.SortNatural;

/**
 * Where a root value came from, plus the tags and comment a user puts on it. One row per
 * root value, created alongside it in {@code ValueService.createRootValue}.
 * <p>
 * Shares its primary key with the root {@link ValueEntity} via {@link MapsId}, so an
 * upload ID is a root value ID. A side record rather than columns on that entity because
 * values are {@link org.hibernate.annotations.Immutable} and read-only cached, so mutable
 * annotations cannot live there. {@link ProcessingEntity} is the same shape.
 */
@Entity(name = "upload")
@Table(indexes = {
        // Folder listing and retention sweeps; folder-only lookups use the leading column
        @Index(name = "idx_upload_folder_uploaded_at", columnList = "folder_id, uploaded_at")
})
public class UploadEntity extends PanacheEntityBase {

    /** Tag column length. Bounded because the column is indexed, not as a product limit. */
    public static final int MAX_TAG_LENGTH = 255;

    @Id
    public Long id;

    @OneToOne(fetch = FetchType.LAZY)
    @MapsId
    @JoinColumn(name = "id")
    public ValueEntity value;

    /** Denormalized so folder queries and bulk deletes never join the value table. */
    @Column(name = "folder_id", nullable = false, updatable = false)
    public long folderId;

    /** Principal name of the uploader; null when anonymous or system-created. */
    @Column(updatable = false)
    public String uploadedBy;

    /** Canonical upload time. {@code value.createdAt} is the same moment, a join away. */
    @CreationTimestamp
    @Column(updatable = false)
    public LocalDateTime uploadedAt;

    /** Never null: every path that creates an upload declares one. */
    @Enumerated(EnumType.STRING)
    @Column(updatable = false, nullable = false)
    public UploadSource source;

    /** File name or URL the payload came from; null for raw bodies. */
    @Column(columnDefinition = "TEXT", updatable = false)
    public String sourceRef;

    /** Payload size in bytes; null when the caller did not know it. */
    @Column(updatable = false)
    public Long size;

    /**
     * Hibernate owns the {@code upload_tag} table and keys it on {@code (upload_id, tag)},
     * which gives set semantics and indexes an upload's own tags; {@code idx_upload_tag}
     * covers the reverse lookup. {@link SortNatural} saves every reader from sorting.
     */
    @ElementCollection(fetch = FetchType.LAZY)
    @CollectionTable(name = "upload_tag",
            joinColumns = @JoinColumn(name = "upload_id"),
            indexes = @Index(name = "idx_upload_tag", columnList = "tag"))
    @Column(name = "tag", nullable = false, length = MAX_TAG_LENGTH)
    @SortNatural
    public SortedSet<String> tags = new TreeSet<>();

    /** Free-form user note on this upload; null when unset. */
    @Column(columnDefinition = "TEXT")
    public String comment;

    public UploadEntity() {
    }

    public UploadEntity(ValueEntity value, long folderId, String uploadedBy, UploadSource source, String sourceRef, Long size) {
        this.value = value;
        this.folderId = folderId;
        this.uploadedBy = uploadedBy;
        this.source = source;
        this.sourceRef = sourceRef;
        this.size = size;
    }

    @Override
    public String toString() {
        return "UploadEntity<" + id + ">[ folderId=" + folderId + " tags=" + tags + " ]";
    }
}
