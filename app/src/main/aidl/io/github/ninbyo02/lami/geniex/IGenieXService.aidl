package io.github.ninbyo02.lami.geniex;

import io.github.ninbyo02.lami.geniex.IGenieXCallback;

interface IGenieXService {
    oneway void generate(long requestId, String modelPath, String projectorPath, String compute,
        String history, long residentOwnerId, int maxOutputTokens, IGenieXCallback callback);
    oneway void cancel(long requestId);
    oneway void probeToolCalling(long requestId, String modelPath, String compute, IGenieXCallback callback);
    oneway void releaseResident(long ownerId);
    oneway void prepareResident(long ownerId, String modelPath, String projectorPath, String compute);
    int getLoadedContextTokens(String modelPath);
}
