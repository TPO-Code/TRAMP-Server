package dev.tramp.server;

/**
 * Records pushed from the TRAMP service to a local client. Each byte array is exactly one UTF-8
 * JSON record without a length prefix; delivery is one-way and asynchronous.
 */
oneway interface ITrampServiceCallback {
    void onRecord(in byte[] record);
}
