package io.hyperfoil.tools.h5m.svc;

import io.airlift.compress.v3.zstd.ZstdCompressor;
import io.airlift.compress.v3.zstd.ZstdDecompressor;
import io.airlift.compress.v3.zstd.ZstdJavaCompressor;
import io.airlift.compress.v3.zstd.ZstdJavaDecompressor;
import io.hyperfoil.tools.h5m.entity.UploadPayloadEntity;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;

import java.util.Arrays;

/**
 * Client-side Zstandard (RFC 8878) codec for {@link UploadPayloadEntity}.
 * Uses thread-local compressor/decompressor instances (auto-selecting native FFM
 * libzstd when available and falling back cleanly to pure-Java Zstd).
 */
public final class UploadPayloadCodec {

    /** Payloads smaller than this threshold are stored uncompressed. */
    public static final int MIN_COMPRESS_BYTES = 256;

    private static final ThreadLocal<ZstdCompressor> COMPRESSOR = ThreadLocal.withInitial(() -> {
        try {
            return ZstdCompressor.create();
        } catch (Throwable ignored) {
            return new ZstdJavaCompressor();
        }
    });

    private static final ThreadLocal<ZstdDecompressor> DECOMPRESSOR = ThreadLocal.withInitial(() -> {
        try {
            return ZstdDecompressor.create();
        } catch (Throwable ignored) {
            return new ZstdJavaDecompressor();
        }
    });

    private UploadPayloadCodec() {
    }

    public record PreparedPayload(short codec, int uncompressedSize, byte[] payload) {
    }

    public static PreparedPayload compress(byte[] utf8Json) {
        if (utf8Json == null) {
            return null;
        }
        int rawLen = utf8Json.length;
        if (rawLen < MIN_COMPRESS_BYTES) {
            return new PreparedPayload(UploadPayloadEntity.CODEC_NONE, rawLen, utf8Json);
        }
        ZstdCompressor compressor = COMPRESSOR.get();
        int maxLen = compressor.maxCompressedLength(rawLen);
        byte[] buf = new byte[maxLen];
        int compressedLen = compressor.compress(utf8Json, 0, rawLen, buf, 0, maxLen);
        if (compressedLen >= rawLen) {
            return new PreparedPayload(UploadPayloadEntity.CODEC_NONE, rawLen, utf8Json);
        }
        byte[] trimmed = compressedLen == buf.length ? buf : Arrays.copyOf(buf, compressedLen);
        return new PreparedPayload(UploadPayloadEntity.CODEC_ZSTD, rawLen, trimmed);
    }

    public static PreparedPayload compress(JqValue data) {
        if (data == null) {
            return null;
        }
        return compress(JqValues.serializeToBytes(data));
    }

    public static byte[] decompressToBytes(short codec, int uncompressedSize, byte[] payload) {
        if (payload == null) {
            return null;
        }
        if (codec == UploadPayloadEntity.CODEC_NONE) {
            return payload;
        }
        if (codec == UploadPayloadEntity.CODEC_ZSTD) {
            ZstdDecompressor decompressor = DECOMPRESSOR.get();
            int targetSize = uncompressedSize;
            if (targetSize < 0) {
                long frameSize = decompressor.getDecompressedSize(payload, 0, payload.length);
                if (frameSize < 0 || frameSize > Integer.MAX_VALUE) {
                    throw new IllegalStateException("Invalid zstd decompressed size: " + frameSize);
                }
                targetSize = (int) frameSize;
            }
            byte[] out = new byte[targetSize];
            int actual = decompressor.decompress(payload, 0, payload.length, out, 0, targetSize);
            return actual == targetSize ? out : Arrays.copyOf(out, actual);
        }
        throw new IllegalArgumentException("Unsupported upload_payload codec: " + codec);
    }

    public static JqValue decompressToJqValue(short codec, int uncompressedSize, byte[] payload) {
        byte[] raw = decompressToBytes(codec, uncompressedSize, payload);
        if (raw == null) {
            return null;
        }
        return JqValues.parseDocument(raw).toLazyJqValue();
    }

    public static JqValue decompressToJqValue(UploadPayloadEntity entity) {
        if (entity == null || entity.payload == null) {
            return null;
        }
        return decompressToJqValue(entity.codec, entity.uncompressedSize, entity.payload);
    }
}
