package io.hyperfoil.tools.h5m.entity;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import org.hibernate.annotations.Immutable;

/**
 * Stores raw uploaded JSON payloads for root {@link ValueEntity} rows in a
 * dedicated table, compressed client-side with Zstandard (RFC 8878).
 * <p>
 * Separating multi-MB root upload blobs from {@code value.data}:
 * <ul>
 *   <li>Keeps the hot {@code value} table lean and cache-friendly</li>
 *   <li>Compresses better than PostgreSQL pglz/lz4 TOAST (and dramatically shrinks SQLite DBs)</li>
 *   <li>Moves compression off PostgreSQL onto parallel upload/fetcher threads (with {@code STORAGE EXTERNAL} on Postgres)</li>
 *   <li>Cuts JDBC wire traffic by ~10-14x on large JSON uploads</li>
 * </ul>
 */
@Entity(name = "upload_payload")
@Immutable
public class UploadPayloadEntity extends PanacheEntityBase {

    /** Raw UTF-8 JSON bytes (used for small payloads where compression does not shrink). */
    public static final short CODEC_NONE = 0;

    /** Standard RFC 8878 Zstandard-compressed UTF-8 JSON bytes. */
    public static final short CODEC_ZSTD = 1;

    @Id
    @Column(name = "value_id")
    public Long valueId;

    @Column(name = "codec", nullable = false)
    public short codec;

    @Column(name = "uncompressed_size", nullable = false)
    public int uncompressedSize;

    @Column(name = "payload", columnDefinition = "BYTEA", nullable = false)
    public byte[] payload;

    public UploadPayloadEntity() {
    }

    public UploadPayloadEntity(long valueId, short codec, int uncompressedSize, byte[] payload) {
        this.valueId = valueId;
        this.codec = codec;
        this.uncompressedSize = uncompressedSize;
        this.payload = payload;
    }
}
