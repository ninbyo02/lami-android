package io.github.ninbyo02.lami.asr.platform.haas;

interface IHaasRecognitionService {
    void prepare(boolean cpuEncoder);
    String transcribe(in byte[] pcm, boolean cpuEncoder);
}
