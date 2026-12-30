// Disposable pathname fixtures for the native decoder.
#include "rar_unrar_witness.fixtures.hpp"
#ifdef CHUNKS_UNRAR_JNI
#include <jni.h>
#endif
#ifdef __ANDROID__
#include <sys/resource.h>
#include <unistd.h>
#endif

#ifndef CHUNKS_UNRAR_JNI
int main(int argc, char **argv) {
    if (argc != 3 && argc != 4 && argc != 5) return 2;
    const bool withManifest = argc == 5;
    if (withManifest) {
        const std::string kind = argv[3];
        if ((kind != "modern5" && kind != "compressed4" && kind != "compressed4-legacy") ||
            std::string(argv[4]) != "--manifest") return 2;
    }
#ifdef __ANDROID__
    // Android shell subprocess only. Scudo reserves large virtual regions,
    // so do not use a host RLIMIT_AS ceiling as an Android memory proof.
    // The decoder's MaxAllocate, output callback and process CPU/file caps
    // remain separate; production process/resource isolation is unproved.
    const struct rlimit cpu = {15, 16}, zero = {0, 0};
    if (setrlimit(RLIMIT_CPU, &cpu) || setrlimit(RLIMIT_FSIZE, &zero) ||
        setrlimit(RLIMIT_CORE, &zero)) return 2;
    alarm(18);
#endif
    const std::string limitText = argv[2];
    if (argc == 3 && limitText != "1048" && limitText != "1047") return 2;
    if (argc >= 4 && limitText != "207050" && limitText != "207049" &&
        (!withManifest || (limitText != "115328" && limitText != "115327"))) return 2;
    std::vector<unsigned char> bytes;
    const size_t limit = static_cast<size_t>(std::stoul(limitText));
    std::string manifest;
    const int status = argc == 3 ? decodeFixture(argv[1], limit, bytes) :
        decodeCorpus(argv[1], argv[3], limit, bytes, nullptr, nullptr, withManifest ? &manifest : nullptr);
    if (status != 0) return status;
    if (withManifest) std::fputs(manifest.c_str(), stderr);
    return std::fwrite(bytes.data(), 1, bytes.size(), stdout) == bytes.size() ? 0 : 4;
}
#elif !defined(CHUNKS_APP_RAR_WORKER)
// Only the separately packaged synthetic witness calls this; no shipping
// native API or production privileges. Do not change process-wide rlimits.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_io_github_gamesbyian_chunks_unrarprobe_WitnessInstrumentation_decode(
    JNIEnv *env, jclass, jstring root, jint limit) {
    const char *raw = env->GetStringUTFChars(root, nullptr);
    if (!raw) return nullptr;
    std::string directory;
    try { directory.assign(raw); }
    catch (...) {
        env->ReleaseStringUTFChars(root, raw);
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "fixture root allocation");
        return nullptr;
    }
    env->ReleaseStringUTFChars(root, raw);
    try {
        std::vector<unsigned char> bytes;
        const int status = decodeFixture(directory, static_cast<size_t>(limit), bytes);
        if (status == 3) return nullptr;
        if (status != 0 || bytes.size() != 1048) {
            env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "unexpected decoder status");
            return nullptr;
        }
        jbyteArray result = env->NewByteArray(static_cast<jsize>(bytes.size()));
        if (result) env->SetByteArrayRegion(result, 0, static_cast<jsize>(bytes.size()),
            reinterpret_cast<const jbyte *>(bytes.data()));
        return result;
    } catch (...) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "unexpected native failure");
        return nullptr;
    }
}
// Same finite, fixture-specific contract, now inside an installed app.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_io_github_gamesbyian_chunks_unrarprobe_WitnessInstrumentation_decodeMulti(
    JNIEnv *env, jclass, jstring root, jint kind, jint limit) {
    const char *kinds[] = {"legacy4", "modern4", "modern5"};
    if (kind < 0 || kind > 2 || (limit != 207050 && limit != 207049)) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "unknown corpus");
        return nullptr;
    }
    const char *raw = env->GetStringUTFChars(root, nullptr);
    if (!raw) return nullptr;
    std::string directory;
    try { directory.assign(raw); }
    catch (...) {
        env->ReleaseStringUTFChars(root, raw);
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "fixture root allocation");
        return nullptr;
    }
    env->ReleaseStringUTFChars(root, raw);
    try {
        std::vector<unsigned char> bytes;
        const int status = decodeCorpus(directory, kinds[kind], static_cast<size_t>(limit), bytes);
        if (status == 3) return nullptr;
        if (status != 0 || bytes.size() != 207050) {
            env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "unexpected corpus decoder status");
            return nullptr;
        }
        jbyteArray result = env->NewByteArray(static_cast<jsize>(bytes.size()));
        if (result) env->SetByteArrayRegion(result, 0, static_cast<jsize>(bytes.size()),
            reinterpret_cast<const jbyte *>(bytes.data()));
        return result;
    } catch (...) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "unexpected native corpus failure");
        return nullptr;
    }
}

#endif
