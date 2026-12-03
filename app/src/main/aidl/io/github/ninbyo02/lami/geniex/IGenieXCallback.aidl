package io.github.ninbyo02.lami.geniex;

oneway interface IGenieXCallback {
    void onToken(String text);
    void onFinished(String text, String finishReason, long inputTokens, long outputTokens);
    void onError(String message);
}
