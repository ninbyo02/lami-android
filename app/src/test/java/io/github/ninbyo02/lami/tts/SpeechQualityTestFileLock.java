package io.github.ninbyo02.lami.tts;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.concurrent.TimeUnit;

/** Holds a real OS file lock in a separate JVM for the stop callback test. */
public final class SpeechQualityTestFileLock {
    private SpeechQualityTestFileLock() {}

    public static void main(String[] args) throws Exception {
        try (var file = new RandomAccessFile(args[0], "rw"); var lock = file.getChannel().lock()) {
            if (!new File(args[1]).createNewFile()) {
                throw new IllegalStateException("The ready file already exists");
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (System.in.available() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
        }
    }
}
