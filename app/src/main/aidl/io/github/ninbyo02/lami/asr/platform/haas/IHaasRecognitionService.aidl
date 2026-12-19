package io.github.ninbyo02.lami.asr.platform.haas;

interface IHaasRecognitionService {
    void prepare();
    String transcribe(in byte[] pcm);
}
