// SPDX-License-Identifier: Apache-2.0
// Adapted from RikkaApps/Shizuku v13.6.0, manager/src/main/jni/adb_pairing.cpp.
#include <jni.h>
#include <openssl/crypto.h>
#include <openssl/curve25519.h>
#include <openssl/evp.h>
#include <openssl/hkdf.h>
#include <new>

namespace {
constexpr uint8_t client_name[] = "adb pair client";
constexpr uint8_t server_name[] = "adb pair server";
constexpr uint8_t key_info[] = "adb pairing_auth aes-128-gcm key";

struct Pairing {
    SPAKE2_CTX* context;
    uint8_t message[SPAKE2_MAX_MSG_SIZE];
    size_t size;
};

jbyteArray as_byte_array(JNIEnv* env, const uint8_t* bytes, size_t size) {
    jbyteArray result = env->NewByteArray(static_cast<jsize>(size));
    if (result != nullptr) {
        env->SetByteArrayRegion(result, 0, static_cast<jsize>(size),
                                reinterpret_cast<const jbyte*>(bytes));
    }
    return result;
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_ninbyo02_lami_sva_adb_PairingCrypto_create(JNIEnv* env, jclass, jbyteArray password) {
    if (password == nullptr || env->GetArrayLength(password) != 70) return 0;
    auto* pairing = new (std::nothrow) Pairing{};
    if (pairing == nullptr) return 0;
    pairing->context = SPAKE2_CTX_new(spake2_role_alice, client_name, sizeof(client_name),
                                      server_name, sizeof(server_name));
    jbyte* bytes = env->GetByteArrayElements(password, nullptr);
    bool success = pairing->context != nullptr && bytes != nullptr &&
            SPAKE2_generate_msg(pairing->context, pairing->message, &pairing->size,
                                sizeof(pairing->message), reinterpret_cast<uint8_t*>(bytes),
                                env->GetArrayLength(password)) == 1;
    if (bytes != nullptr) env->ReleaseByteArrayElements(password, bytes, JNI_ABORT);
    if (!success) {
        SPAKE2_CTX_free(pairing->context);
        delete pairing;
        return 0;
    }
    return reinterpret_cast<jlong>(pairing);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_io_github_ninbyo02_lami_sva_adb_PairingCrypto_message(JNIEnv* env, jclass, jlong handle) {
    auto* pairing = reinterpret_cast<Pairing*>(handle);
    if (pairing == nullptr) return nullptr;
    return as_byte_array(env, pairing->message, pairing->size);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_io_github_ninbyo02_lami_sva_adb_PairingCrypto_deriveKey(JNIEnv* env, jclass, jlong handle,
                                                            jbyteArray peer_message) {
    auto* pairing = reinterpret_cast<Pairing*>(handle);
    if (pairing == nullptr || peer_message == nullptr ||
        env->GetArrayLength(peer_message) != SPAKE2_MAX_MSG_SIZE) return nullptr;
    jbyte* peer = env->GetByteArrayElements(peer_message, nullptr);
    if (peer == nullptr) return nullptr;
    uint8_t material[SPAKE2_MAX_KEY_SIZE];
    size_t material_size = 0;
    int ok = SPAKE2_process_msg(pairing->context, material, &material_size, sizeof(material),
                                 reinterpret_cast<uint8_t*>(peer), env->GetArrayLength(peer_message));
    env->ReleaseByteArrayElements(peer_message, peer, JNI_ABORT);
    uint8_t key[16];
    if (ok == 1) {
        ok = HKDF(key, sizeof(key), EVP_sha256(), material, material_size, nullptr, 0,
                  key_info, sizeof(key_info) - 1);
    }
    jbyteArray result = ok == 1 ? as_byte_array(env, key, sizeof(key)) : nullptr;
    OPENSSL_cleanse(material, sizeof(material));
    OPENSSL_cleanse(key, sizeof(key));
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_sva_adb_PairingCrypto_destroy(JNIEnv*, jclass, jlong handle) {
    auto* pairing = reinterpret_cast<Pairing*>(handle);
    if (pairing == nullptr) return;
    SPAKE2_CTX_free(pairing->context);
    delete pairing;
}
