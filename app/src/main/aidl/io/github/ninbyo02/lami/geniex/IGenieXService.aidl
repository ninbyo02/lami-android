package io.github.ninbyo02.lami.geniex;

import io.github.ninbyo02.lami.geniex.IGenieXCallback;

oneway interface IGenieXService {
    void generate(long requestId, String modelPath, String projectorPath, String compute,
        String history, long residentOwnerId, int maxOutputTokens, IGenieXCallback callback);
    void cancel(long requestId);
    void probeToolCalling(long requestId, String modelPath, String compute, IGenieXCallback callback);
    void releaseResident(long ownerId);
    void prepareResident(long ownerId, String modelPath, String projectorPath, String compute);
}
