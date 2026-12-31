#pragma once

#include <cstdint>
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
    auto &w = *reinterpret_cast<DecodeCallbacks *>(user);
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
    DecodeCallbacks w;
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
