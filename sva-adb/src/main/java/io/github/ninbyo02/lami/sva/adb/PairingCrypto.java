package io.github.ninbyo02.lami.sva.adb;

final class PairingCrypto implements AutoCloseable {
    static {
        System.loadLibrary("lami_adb_pairing");
    }

    private long handle;

    PairingCrypto(byte[] password) {
        handle = create(password);
        if (handle == 0) throw new IllegalStateException("Could not initialize ADB pairing");
    }

    byte[] message() {
        return message(handle);
    }

    byte[] deriveKey(byte[] peerMessage) {
        return deriveKey(handle, peerMessage);
    }

    @Override
    public void close() {
        if (handle != 0) {
            destroy(handle);
            handle = 0;
        }
    }

    private static native long create(byte[] password);
    private static native byte[] message(long handle);
    private static native byte[] deriveKey(long handle, byte[] peerMessage);
    private static native void destroy(long handle);
}
