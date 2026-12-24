package io.github.ninbyo02.lami.asr.platform.sva;

/** A loaded recognition model owned by one shell service client. */
interface SvaRecognitionSession extends AutoCloseable {
    void start(byte[] model, int threshold) throws Exception;
    boolean rearm() throws Exception;
    @Override void close();
}
