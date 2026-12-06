package io.github.ninbyo02.lami.geniex;

import com.geniex.sdk.bean.GenerationConfig;
import com.geniex.sdk.bean.LLMTokenCallback;
import com.geniex.sdk.bean.LlmApplyChatTemplateOutput;
import com.geniex.sdk.bean.VlmCapabilities;
import com.geniex.sdk.bean.VlmChatMessage;
import com.geniex.sdk.bean.VlmCreateInput;
import com.geniex.sdk.jni.Vlm;
import java.io.Closeable;
import kotlin.Pair;

// The pinned SDK's Kotlin wrapper does not expose its native capability query.
final class GenieXVlmNative implements Closeable {
    private final Vlm binding = new Vlm();
    private long handle;

    GenieXVlmNative(VlmCreateInput input) {
        handle = binding.create(input);
        if (handle == 0L) {
            throw new IllegalStateException("GenieX でモデルを読み込めませんでした");
        }
    }

    VlmCapabilities getCapabilities() {
        return binding.getCapabilities(handle);
    }

    LlmApplyChatTemplateOutput applyChatTemplate(VlmChatMessage[] messages) {
        return binding.applyChatTemplate(handle, messages, null, false, false);
    }

    Pair<String[], String[]> extractMediaPaths(VlmChatMessage[] messages) {
        return binding.extractMediaPaths(messages);
    }

    void generate(String prompt, GenerationConfig config, LLMTokenCallback callback) {
        binding.generate(handle, prompt, config, callback);
    }

    void stopStream() {
        binding.stopStream(handle);
    }

    void reset() {
        if (binding.reset(handle) != 0) {
            throw new IllegalStateException("GenieX の推論状態を消去できませんでした");
        }
    }

    @Override
    public void close() {
        if (handle != 0L) {
            long closingHandle = handle;
            handle = 0L;
            binding.destroy(closingHandle);
        }
    }
}
