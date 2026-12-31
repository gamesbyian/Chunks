#include "../app/src/main/cpp/rar/rar_member_manifest.hpp"
#include <cassert>
#include <iostream>
#include <utility>

static bool add(BoundedMemberManifest &manifest, const wchar_t *name, size_t capacity, size_t size) {
    BoundedMemberManifest::Digest digest{};
    digest.back() = 0xaf;
    return manifest.begin(name, capacity, size) && manifest.confirm(digest);
}

int main() {
    BoundedMemberManifest manifest;
    assert(add(manifest, L"vols\\bigfile.txt", 17, 205000));
    assert(add(manifest, L"vols/smallfile.txt", 19, 2050));
    const auto exact = manifest.wire();
    const auto hex = std::string(62, '0') + "af\n";
    assert(exact == "205000:vols/bigfile.txt:" + hex + "2050:vols/smallfile.txt:" + hex);
    assert(!manifest.confirm({}));
    BoundedMemberManifest pending;
    assert(pending.begin(L"one", 4, 0));
    assert(pending.wire().empty());
    assert(!pending.begin(L"two", 4, 0));
    assert(pending.confirm({}));
    assert(pending.wire() == "0:one:" + std::string(64, '0') + "\n");
    for (const auto &name : {L"VOLS/BigFile.TXT", L"vols", L"vols/bigfile.txt/child",
                            L"/absolute", L"C:\\drive", L"../up", L"a/../b", L"a//b", L"a/",
                            L"a./b", L"b\nline", L"a/b/c/d/e/f/g/h/i/j/k/l/m/n/o/p/q", L"lost\xe080" L"byte", L"half\xd83d", L"next\u0085line"})
        assert(!add(manifest, name, std::char_traits<wchar_t>::length(name) + 1, 1));
    assert(!add(manifest, L"unterminated", 4, 1));
    assert(manifest.wire() == exact);
    BoundedMemberManifest punctuation;
    const wchar_t readable[] = L"Folder 1/Read me, please (2).txt";
    assert(add(punctuation, readable, sizeof(readable) / sizeof(*readable), 7));
    assert(punctuation.wire() == "7:Folder 1/Read me, please (2).txt:" + hex);
    for (const auto &name : {L"folder 1/read ME, please (2).txt", L"folder 1", L"leading/ space",
                             L"trailing /space", L"outer ", L" x", L".. /x", L"line\tbreak"})
        assert(!add(punctuation, name, std::char_traits<wchar_t>::length(name) + 1, 1));
    BoundedMemberManifest firstParent;
    assert(add(firstParent, L"dir", 4, 1));
    assert(add(firstParent, L"dir-neighbor", 13, 1));
    assert(!add(firstParent, L"DIR/file", 9, 1));
    BoundedMemberManifest ordinary;
    for (const auto &item : {std::make_pair(L"Don't Stop [Live] & More!.flac", "Don%27t Stop %5BLive%5D %26 More%21.flac"),
                             std::make_pair(L"100%25:a", "100%2525%3Aa"),
                             std::make_pair(L"caf\u00e9/\u65e5\u672c \U00020bb7.txt", "caf%C3%A9/%E6%97%A5%E6%9C%AC %F0%A0%AE%B7.txt")}) {
        const auto before = ordinary.wire().size();
        assert(add(ordinary, item.first, std::wstring(item.first).size() + 1, 7));
        assert(ordinary.wire().substr(before) == std::string("7:") + item.second + ":" + hex);
    }
    assert(!add(ordinary, L"CAF\u00e9", 5, 1));
    assert(!add(ordinary, L"caf\u00e9/\u65e5\u672c \U00020bb7.TXT", 16, 1));
    BoundedMemberManifest countBound;
    for (size_t i = 0; i < BoundedMemberManifest::maxMembers; ++i) {
        const auto name = L"member-" + std::to_wstring(i);
        assert(add(countBound, name.c_str(), name.size() + 1, 1));
    }
    assert(!add(countBound, L"one-more", 9, 1));
    BoundedMemberManifest wireBound;
    size_t held = 0;
    for (int i = 0; i < 1000; ++i) {
        const auto name = std::wstring(500, L'a') + std::to_wstring(1000 + i);
        if (!add(wireBound, name.c_str(), name.size() + 1, 207050)) break;
        ++held;
    }
    assert(held > 300 && held < 1000);
    assert(wireBound.wire().size() <= BoundedMemberManifest::maxWire);
    const auto longest = std::wstring(512, L'c'), tooLong = std::wstring(513, L'a');
    assert(add(manifest, longest.c_str(), longest.size() + 1, 1));
    assert(!add(manifest, tooLong.c_str(), tooLong.size() + 1, 1));
    std::cout << "CHUNKS_UNRAR_MANIFEST: path_and_wire_controls=pass\n";
}
