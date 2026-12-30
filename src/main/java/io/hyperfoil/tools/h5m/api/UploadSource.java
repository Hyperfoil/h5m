package io.hyperfoil.tools.h5m.api;

/**
 * How an upload arrived in the system.
 * <p>
 * Recorded on the {@link Upload} alongside {@code sourceRef}, which carries the
 * specifics (the file name or the URL). Always set: every path that creates an upload
 * declares where it came from.
 */
public enum UploadSource {
    /** Posted as a raw JSON body. */
    RAW,
    /** Fetched by the server from a URL. */
    URL,
    /** Uploaded as a multipart file. */
    FILE,
    /** Created by the command line client. */
    CLI,
    /** Imported from a legacy Horreum instance. */
    LEGACY,
    /** Created by a test or a benchmark, with {@code sourceRef} naming it. */
    TEST
}
