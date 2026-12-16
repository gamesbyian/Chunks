// Disposable decoder selection experiment. No application integration or output writer.
#include <cstdio>
#include <cstdlib>
#include <cwchar>
#include <cstring>
#include <string>
#include <vector>
#include <cstdint>
#include <utility>
#include <algorithm>
#include <iterator>
#ifdef CHUNKS_UNRAR_JNI
#include <jni.h>
#endif
#include "dll.hpp"
#include "rartypes.hpp"
#include "sha256.hpp"
#include "rar_unrar_witness.manifest.hpp"
#ifdef __ANDROID__
#include <sys/resource.h>
#include <unistd.h>
#endif

using WriteDecoded = bool (*)(void *, const unsigned char *, size_t);

// Shared with the app worker. A supported Android ABI has a 64-bit size_t.
static constexpr size_t reviewedMaxVolumes = 256;
static constexpr uint64_t reviewedMaxOutput = 64ull * 1024u * 1024u * 1024u;
static_assert(sizeof(size_t) >= 8, "archive limits need 64-bit sizes");

// Wall-clock allowance for one bounded decode: fixed setup plus a slow-device throughput floor.
static unsigned reviewedRuntimeSeconds(uint64_t inputBytes, uint64_t outputBytes) {
    const uint64_t seconds = 10 + (inputBytes + outputBytes) / (2u * 1024u * 1024u);
    return static_cast<unsigned>(seconds > 86400 ? 86400 : seconds);
}


struct Witness {
    std::vector<std::string> next;
    std::vector<std::wstring> nextWide;
    std::vector<unsigned char> bytes;
    size_t limit;
    size_t written = 0;
    WriteDecoded output = nullptr;
    void *outputContext = nullptr;
    sha256_context *memberDigest = nullptr;
    const signed char *password = nullptr;
    size_t passwordLength = 0;
    unsigned requests = 0;
    size_t narrowSeen = 0;
    size_t wideSeen = 0;
    bool refused = false;
};

static int CALLBACK receive(UINT message, LPARAM user, LPARAM p1, LPARAM p2) {
    auto &w = *reinterpret_cast<Witness *>(user);
    auto refuse = [&]() { w.refused = true; return -1; };
    switch (message) {
    case UCM_PROCESSDATA:
        if (w.refused || p1 == 0 || p2 <= 0 || static_cast<size_t>(p2) > w.limit - w.written)
            return refuse();
        try {
            const auto *data = reinterpret_cast<const unsigned char *>(p1);
            const auto count = static_cast<size_t>(p2);
            if (w.output) {
                if (!w.output(w.outputContext, data, count)) return refuse();
            } else {
                w.bytes.insert(w.bytes.end(), data, data + count);
            }
            if (w.memberDigest) sha256_process(w.memberDigest, data, count);
            w.written += count;
        } catch (...) { return refuse(); }
        return 1;
    case UCM_CHANGEVOLUME:
        if (p2 != RAR_VOL_NOTIFY || !p1 || w.narrowSeen >= w.next.size() ||
            w.next[w.narrowSeen] != reinterpret_cast<const char *>(p1))
            return refuse();
        ++w.narrowSeen;
        return 1;
    case UCM_CHANGEVOLUMEW:
        if (p2 != RAR_VOL_NOTIFY || !p1 || w.wideSeen >= w.nextWide.size() ||
            w.nextWide[w.wideSeen] != reinterpret_cast<const wchar_t *>(p1))
            return refuse();
        ++w.wideSeen;
        return 1;
    case UCM_NEEDPASSWORDW: {
        if (w.refused || !p1 || !w.password || !w.passwordLength || w.passwordLength > 64 ||
            p2 <= 0 || static_cast<size_t>(p2) <= w.passwordLength || ++w.requests > 2 * reviewedMaxVolumes + 8)
            return refuse();
        auto *target = reinterpret_cast<wchar_t *>(p1);
        for (size_t i = 0; i < w.passwordLength; ++i) {
            if (w.password[i] < 32 || w.password[i] > 126) return refuse();
            target[i] = w.password[i];
        }
        target[w.passwordLength] = 0;
        return 1;
    }
    default:
        // No narrow password conversion, dictionary overrides or guessed names.
        return refuse();
    }
}

// Shared fixed-fixture decoder for both disposable transports. Never calls
// RAR_EXTRACT, never accepts arbitrary members or writes an output path.
static int decodeFixture(const std::string &directory, size_t limit,
                         std::vector<unsigned char> &decoded) {
    if (limit != 1048 && limit != 1047) return 2;
    const std::string first = directory + "/Verified.part1.rar";
    Witness w;
    w.next.push_back(directory + "/Verified.part2.rar");
    w.nextWide.emplace_back(w.next[0].begin(), w.next[0].end());
    w.limit = limit;
    RAROpenArchiveDataEx open{};
    open.ArcName = const_cast<char *>(first.c_str());
    open.OpenMode = RAR_OM_EXTRACT;
    open.Callback = receive;
    open.UserData = reinterpret_cast<LPARAM>(&w);
    open.MaxAllocate = 128;  // MiB, independent process address-space limit also applied.
    open.MaxRuntime = 10;
    open.MaxDiskWrite = 1;
    auto handle = RAROpenArchiveEx(&open);
    if (!handle || open.OpenResult != ERAR_SUCCESS) {
        if (handle) RARCloseArchive(handle);
        std::fprintf(stderr, "open refused: %u\n", open.OpenResult);
        return 3;
    }
    auto finish = [&](int code) {
        const int closed = RARCloseArchive(handle);
        return code == 0 && closed != ERAR_SUCCESS ? 3 : code;
    };
    if (w.refused || (open.Flags & (ROADF_VOLUME | ROADF_FIRSTVOLUME)) !=
        (ROADF_VOLUME | ROADF_FIRSTVOLUME) || (open.Flags & ROADF_ENCHEADERS))
        return finish(3);
    RARHeaderDataEx header{};
    int status = RARReadHeaderEx(handle, &header);
    if (status != ERAR_SUCCESS || w.refused ||
        std::wcscmp(header.FileNameW, L"known.bin") != 0 ||
        (header.Flags & (RHDF_ENCRYPTED | RHDF_DIRECTORY | RHDF_SPLITBEFORE)) ||
        header.RedirType != 0 || header.UnpSizeHigh != 0 || header.UnpSize != 1048 ||
        header.UnpSize > w.limit) {
        std::fprintf(stderr, "member refused: %d\n", status);
        return finish(3);
    }
    // RAR_TEST performs the native checksum verification and sends decoded
    // bytes to the callback. RAR_EXTRACT is deliberately never called.
    status = RARProcessFile(handle, RAR_TEST, nullptr, nullptr);
    if (status != ERAR_SUCCESS || w.refused || w.written != 1048 ||
        w.narrowSeen != w.next.size() || w.wideSeen != w.nextWide.size()) {
        std::fprintf(stderr, "test refused: %d bytes=%zu narrow=%zu wide=%zu\n",
                     status, w.written, w.narrowSeen, w.wideSeen);
        return finish(3);
    }
    RARHeaderDataEx end{};
    if (RARReadHeaderEx(handle, &end) != ERAR_END_ARCHIVE || w.refused)
        return finish(3);
    if (finish(0) != 0) return 3;
    decoded = std::move(w.bytes);
    return 0;
}

static const size_t compressed4OutputBytes = 115328;
static const std::vector<std::string> compressed4Volumes = {
    "test-documents.part1.rar", "test-documents.part2.rar", "test-documents.part3.rar"
};
static const std::vector<std::string> compressed4LegacyVolumes = {
    "test-documents.rar", "test-documents.r00", "test-documents.r01"
};

static bool regularMember(const RARHeaderDataEx &header) {
    // RARReadHeaderEx normalizes HostOS to Win32 (2) or Unix (3).
    // A FIFO or device can have no RedirType, so check file type separately.
    if (header.HostOS == 3) return (header.FileAttr & 0xf000) == 0x8000;
    if (header.HostOS == 2) return (header.FileAttr & (0x10 | 0x40 | 0x400)) == 0;
    return false;
}

// Format-agnostic bounded member decoding. Callers must supply the exact
// synthetic roster via the pre-open descriptor gate and a private output sink.
// No real paths, extraction mode, persistent password or fixture-specific output.
static int decodeReviewedRoster(const std::vector<std::string> &names, size_t limit,
                                WriteDecoded output, void *context, std::string &manifest,
                                const signed char *password, size_t length, unsigned runtime = 10) {
    manifest.clear();
    if (names.empty() || names.size() > reviewedMaxVolumes || limit == 0 ||
        limit > reviewedMaxOutput || !output || runtime == 0) return 3;
    Witness w;
    w.limit = limit;
    w.password = password;
    w.passwordLength = length;
    w.output = output;
    w.outputContext = context;
    for (size_t i = 1; i < names.size(); ++i) {
        w.next.push_back(names[i]);
        w.nextWide.emplace_back(names[i].begin(), names[i].end());
    }
    RAROpenArchiveDataEx open{};
    open.ArcName = const_cast<char *>(names.front().c_str());
    open.OpenMode = RAR_OM_EXTRACT;
    open.Callback = receive;
    open.UserData = reinterpret_cast<LPARAM>(&w);
    open.MaxAllocate = 128;
    open.MaxRuntime = runtime;
    open.MaxDiskWrite = 1;
    auto handle = RAROpenArchiveEx(&open);
    if (!handle || open.OpenResult != ERAR_SUCCESS) {
        if (handle) RARCloseArchive(handle);
        return 3;
    }
    // The handle is closed on every normal failure, including invalid metadata.
    auto finish = [&](int code) {
        const int closed = RARCloseArchive(handle);
        return code == 0 && closed != ERAR_SUCCESS ? 3 : code;
    };
    const unsigned volume = ROADF_VOLUME | ROADF_FIRSTVOLUME;
    if (w.refused || (names.size() == 1 ? (open.Flags & ROADF_VOLUME) != 0 :
        (open.Flags & volume) != volume) || (!length && (open.Flags & ROADF_ENCHEADERS)))
        return finish(3);
    BoundedMemberManifest members;
    // RAR4 empty entries can pass RAR_TEST even with an incorrect password.
    bool testedEncryptedBytes = false;
    size_t count = 0;
    for (;;) {
        RARHeaderDataEx h{};
        const int status = RARReadHeaderEx(handle, &h);
        if (status == ERAR_END_ARCHIVE) break;
        if (status != ERAR_SUCCESS || w.refused ||
            (!length && (h.Flags & RHDF_ENCRYPTED)) || (h.Flags & (RHDF_DIRECTORY | RHDF_SPLITBEFORE)) ||
            h.RedirType != 0 || !regularMember(h))
            return finish(3);
        const uint64_t unpacked = (static_cast<uint64_t>(h.UnpSizeHigh) << 32) | h.UnpSize;
        if (unpacked > limit - w.written ||
            !members.begin(h.FileNameW, sizeof(h.FileNameW) / sizeof(h.FileNameW[0]), static_cast<size_t>(unpacked)))
            return finish(3);
        sha256_context memberDigest{};
        sha256_init(&memberDigest);
        w.memberDigest = &memberDigest;
        const size_t before = w.written;
        w.limit = before + static_cast<size_t>(unpacked);
        const int decoded = RARProcessFile(handle, RAR_TEST, nullptr, nullptr);
        w.memberDigest = nullptr;
        if (decoded != ERAR_SUCCESS || w.refused || w.written - before != unpacked)
            return finish(3);
        BoundedMemberManifest::Digest digest{};
        sha256_done(&memberDigest, digest.data());
        if (!members.confirm(digest)) return finish(3);
        if ((h.Flags & RHDF_ENCRYPTED) && h.UnpSize > 0) testedEncryptedBytes = true;
        w.limit = limit;
        ++count;
    }
    if (!count || (length && (!w.requests || !testedEncryptedBytes)) || w.refused || w.narrowSeen != w.next.size() || w.wideSeen != w.nextWide.size())
        return finish(3);
    if (finish(0) != 0) return 3;
    manifest = members.wire();
    return 0;
}

// Independently generated upstream regression corpus, exact volume transitions
// and output limits. The original fixed fixtures remain mandatory.
static int decodeCorpus(const std::string &root, const std::string &kind,
                        size_t limit, std::vector<unsigned char> &decoded,
                        WriteDecoded output = nullptr, void *outputContext = nullptr,
                        std::string *manifest = nullptr) {
    const bool legacy = kind == "legacy4";
    const bool compressed4Legacy = kind == "compressed4-legacy";
    const bool compressed4 = kind == "compressed4" || compressed4Legacy;
    if (!legacy && kind != "modern4" && kind != "modern5" && (!compressed4 || !manifest)) return 2;
    const size_t expectedBytes = compressed4 ? compressed4OutputBytes : 207050;
    if (limit != expectedBytes && limit != expectedBytes - 1) return 2;
    const std::vector<std::string> names = compressed4Legacy ? compressed4LegacyVolumes :
        compressed4 ? compressed4Volumes : legacy ?
        std::vector<std::string>{"rar3-old.rar", "rar3-old.r00", "rar3-old.r01"} :
        (kind == "modern4" ?
            std::vector<std::string>{"rar3-vols.part1.rar", "rar3-vols.part2.rar", "rar3-vols.part3.rar"} :
            std::vector<std::string>{"rar5-vols.part1.rar", "rar5-vols.part2.rar", "rar5-vols.part3.rar"});
    Witness w;
    w.limit = limit;
    w.output = output;
    w.outputContext = outputContext;
    for (size_t i = 1; i < names.size(); ++i) {
        w.next.push_back(root + "/" + names[i]);
        w.nextWide.emplace_back(w.next.back().begin(), w.next.back().end());
    }
    std::string first = root + "/" + names[0];
    RAROpenArchiveDataEx open{};
    open.ArcName = const_cast<char *>(first.c_str());
    open.OpenMode = RAR_OM_EXTRACT;
    open.Callback = receive;
    open.UserData = reinterpret_cast<LPARAM>(&w);
    open.MaxAllocate = 128;
    open.MaxRuntime = 10;
    open.MaxDiskWrite = 1;
    auto handle = RAROpenArchiveEx(&open);
    if (!handle || open.OpenResult != ERAR_SUCCESS) {
        if (handle) RARCloseArchive(handle);
        return 3;
    }
    auto finish = [&](int code) {
        const int closed = RARCloseArchive(handle);
        return code == 0 && closed != ERAR_SUCCESS ? 3 : code;
    };
    if (w.refused || (open.Flags & (ROADF_VOLUME | ROADF_FIRSTVOLUME)) !=
        (ROADF_VOLUME | ROADF_FIRSTVOLUME) || (open.Flags & ROADF_ENCHEADERS))
        return finish(3);
    const wchar_t *expectedNames[] = {L"vols/bigfile.txt", L"vols/smallfile.txt"};
    const size_t sizes[] = {205000, 2050};
    const unsigned crc[] = {0x509ad74c, 0xd08a1f86};
    BoundedMemberManifest members;
    size_t count = 0;
    for (;; ++count) {
        RARHeaderDataEx h{};
        const int headerStatus = RARReadHeaderEx(handle, &h);
        if (headerStatus == ERAR_END_ARCHIVE) break;
        if (headerStatus != ERAR_SUCCESS || w.refused ||
            (h.Flags & (RHDF_ENCRYPTED | RHDF_DIRECTORY | RHDF_SPLITBEFORE)) ||
            h.RedirType != 0 || h.UnpSizeHigh != 0 || h.UnpSize > limit - w.written)
            return finish(3);
        sha256_context memberDigest{};
        if (manifest) {
            if (!regularMember(h) ||
                !members.begin(h.FileNameW, sizeof(h.FileNameW) / sizeof(h.FileNameW[0]), h.UnpSize))
                return finish(3);
            sha256_init(&memberDigest);
            w.memberDigest = &memberDigest;
        } else {
            // Keep the original corpus checks on the original entrypoints.
            std::wstring name(h.FileNameW, std::find(std::begin(h.FileNameW), std::end(h.FileNameW), L'\0'));
            std::replace(name.begin(), name.end(), L'\\', L'/');
            if (count >= 2 || name != expectedNames[count] || h.UnpSize != sizes[count] ||
                (count == 1 && h.FileCRC != crc[count])) return finish(3);
        }
        const size_t before = w.written;
        w.limit = before + h.UnpSize;
        const int decodedStatus = RARProcessFile(handle, RAR_TEST, nullptr, nullptr);
        w.memberDigest = nullptr;
        if (decodedStatus != ERAR_SUCCESS ||
            w.refused || w.written - before != h.UnpSize)
            return finish(3);
        if (manifest) {
            BoundedMemberManifest::Digest digest{};
            sha256_done(&memberDigest, digest.data());
            if (!members.confirm(digest)) return finish(3);
        }
        w.limit = limit;
    }
    if (count == 0 || (!manifest && count != 2) || w.written != expectedBytes || w.refused ||
        w.narrowSeen != w.next.size() || w.wideSeen != w.nextWide.size())
        return finish(3);
    if (finish(0) != 0) return 3;
    if (manifest) *manifest = members.wire();
    decoded = std::move(w.bytes);
    return 0;
}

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
