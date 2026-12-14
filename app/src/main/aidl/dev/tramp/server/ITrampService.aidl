package dev.tramp.server;

import dev.tramp.server.ITrampServiceCallback;

/**
 * The versioned local Android binding of the TRAMP protocol.
 *
 * The first record on every connection must be `hello`, exactly as on the network binding. The
 * service verifies the caller's UID and signing identity before a connection is created.
 */
interface ITrampService {
    int open(ITrampServiceCallback callback);

    void send(int connectionId, in byte[] record);

    void close(int connectionId);

    /** Binder interface version; incremented only for incompatible AIDL changes. */
    int getBinderVersion();

    /** The TRAMP protocol specification revision implemented by this server. */
    String getProtocolRevision();
}
