#pragma once

#include <algorithm>
#include <cstdio>
#include <cwchar>
#include <iterator>
#include "../app/src/main/cpp/rar/reviewed_rar_decoder.hpp"

// Only fixed witness fixtures collect output in memory.
static bool appendFixtureBytes(void *context, const unsigned char *data, size_t count) {
    auto &bytes = *static_cast<std::vector<unsigned char> *>(context);
    bytes.insert(bytes.end(), data, data + count);
    return true;
}

// Shared fixed-fixture decoder for both disposable transports. Never calls
// RAR_EXTRACT, never accepts arbitrary members or writes an output path.
static int decodeFixture(const std::string &directory, size_t limit,
                         std::vector<unsigned char> &decoded) {
    if (limit != 1048 && limit != 1047) return 2;
    const std::string first = directory + "/Verified.part1.rar";
    std::vector<unsigned char> bytes;
    DecodeCallbacks w(appendFixtureBytes, &bytes, limit);
    w.next.push_back(directory + "/Verified.part2.rar");
    w.nextWide.emplace_back(w.next[0].begin(), w.next[0].end());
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
    decoded = std::move(bytes);
    return 0;
}

static const size_t compressed4OutputBytes = 115328;
static const std::vector<std::string> compressed4Volumes = {
    "test-documents.part1.rar", "test-documents.part2.rar", "test-documents.part3.rar"
};
static const std::vector<std::string> compressed4LegacyVolumes = {
    "test-documents.rar", "test-documents.r00", "test-documents.r01"
};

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
    std::vector<unsigned char> bytes;
    DecodeCallbacks w(output ? output : appendFixtureBytes, output ? outputContext : &bytes, limit);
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
    decoded = std::move(bytes);
    return 0;
}
