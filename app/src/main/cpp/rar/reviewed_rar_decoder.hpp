#pragma once

#include <cstdint>
#include <memory>
#include <string>
#include <utility>
#include <vector>
#include "dll.hpp"
#include "rartypes.hpp"
#include "sha256.hpp"
#include "rar_member_manifest.hpp"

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


struct DecodeCallbacks {
    DecodeCallbacks(const std::vector<std::string> &roster, WriteDecoded sink, void *context, size_t maxBytes)
        : volumes(roster), limit(maxBytes), output(sink), outputContext(context) {}

    const std::vector<std::string> &volumes;
    size_t limit;
    size_t written = 0;
    WriteDecoded const output;
    void *const outputContext;
    sha256_context *memberDigest = nullptr;
    const signed char *password = nullptr;
    size_t passwordLength = 0;
    unsigned requests = 0;
    size_t nextNarrow = 1;
    size_t nextWide = 1;
    bool refused = false;

    bool allVolumesSeen() const { return nextNarrow == volumes.size() && nextWide == volumes.size(); }
};

// Both notification encodings report the same synthetic ASCII path.
static bool sameVolume(const std::string &expected, const wchar_t *actual) {
    for (size_t i = 0; i < expected.size(); ++i)
        if (static_cast<wchar_t>(expected[i]) != actual[i]) return false;
    return actual[expected.size()] == L'\0';
}

static int CALLBACK receive(UINT message, LPARAM user, LPARAM p1, LPARAM p2) {
    auto &w = *reinterpret_cast<DecodeCallbacks *>(user);
    auto refuse = [&]() { w.refused = true; return -1; };
    switch (message) {
    case UCM_PROCESSDATA:
        if (w.refused || p1 == 0 || p2 <= 0 || static_cast<size_t>(p2) > w.limit - w.written)
            return refuse();
        try {
            const auto *data = reinterpret_cast<const unsigned char *>(p1);
            const auto count = static_cast<size_t>(p2);
            if (!w.output(w.outputContext, data, count)) return refuse();
            if (w.memberDigest) sha256_process(w.memberDigest, data, count);
            w.written += count;
        } catch (...) { return refuse(); }
        return 1;
    case UCM_CHANGEVOLUME:
        if (p2 != RAR_VOL_NOTIFY || !p1 || w.nextNarrow >= w.volumes.size() ||
            w.volumes[w.nextNarrow] != reinterpret_cast<const char *>(p1))
            return refuse();
        ++w.nextNarrow;
        return 1;
    case UCM_CHANGEVOLUMEW:
        if (p2 != RAR_VOL_NOTIFY || !p1 || w.nextWide >= w.volumes.size() ||
            !sameVolume(w.volumes[w.nextWide], reinterpret_cast<const wchar_t *>(p1)))
            return refuse();
        ++w.nextWide;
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
    DecodeCallbacks w(names, output, context, limit);
    w.password = password;
    w.passwordLength = length;
    RAROpenArchiveDataEx open{};
    open.ArcName = const_cast<char *>(names.front().c_str());
    open.OpenMode = RAR_OM_EXTRACT;
    open.Callback = receive;
    open.UserData = reinterpret_cast<LPARAM>(&w);
    open.MaxAllocate = 128;
    open.MaxRuntime = runtime;
    open.MaxDiskWrite = 1;
    std::unique_ptr<void, decltype(&RARCloseArchive)> archive(RAROpenArchiveEx(&open), RARCloseArchive);
    if (!archive || open.OpenResult != ERAR_SUCCESS) return 3;
    auto handle = archive.get();
    const unsigned volume = ROADF_VOLUME | ROADF_FIRSTVOLUME;
    if (w.refused || (names.size() == 1 ? (open.Flags & ROADF_VOLUME) != 0 :
        (open.Flags & volume) != volume) || (!length && (open.Flags & ROADF_ENCHEADERS)))
        return 3;
    BoundedMemberManifest members;
    // RAR4 empty entries can pass RAR_TEST even with an incorrect password.
    bool testedEncryptedBytes = false;
    for (;;) {
        RARHeaderDataEx h{};
        const int status = RARReadHeaderEx(handle, &h);
        if (status == ERAR_END_ARCHIVE) break;
        if (status != ERAR_SUCCESS || w.refused ||
            (!length && (h.Flags & RHDF_ENCRYPTED)) || (h.Flags & (RHDF_DIRECTORY | RHDF_SPLITBEFORE)) ||
            h.RedirType != 0 || !regularMember(h))
            return 3;
        const uint64_t unpacked = (static_cast<uint64_t>(h.UnpSizeHigh) << 32) | h.UnpSize;
        if (unpacked > limit - w.written ||
            !members.begin(h.FileNameW, sizeof(h.FileNameW) / sizeof(h.FileNameW[0]), static_cast<size_t>(unpacked)))
            return 3;
        sha256_context memberDigest{};
        sha256_init(&memberDigest);
        w.memberDigest = &memberDigest;
        const size_t before = w.written;
        w.limit = before + static_cast<size_t>(unpacked);
        const int decoded = RARProcessFile(handle, RAR_TEST, nullptr, nullptr);
        w.memberDigest = nullptr;
        if (decoded != ERAR_SUCCESS || w.refused || w.written - before != unpacked)
            return 3;
        BoundedMemberManifest::Digest digest{};
        sha256_done(&memberDigest, digest.data());
        if (!members.confirm(digest)) return 3;
        if ((h.Flags & RHDF_ENCRYPTED) && unpacked > 0) testedEncryptedBytes = true;
        w.limit = limit;
    }
    if (members.wire().empty() || (length && (!w.requests || !testedEncryptedBytes)) || w.refused || !w.allVolumesSeen())
        return 3;
    if (RARCloseArchive(archive.release()) != ERAR_SUCCESS) return 3;
    manifest = std::move(members).takeWire();
    return 0;
}
