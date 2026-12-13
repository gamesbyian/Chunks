#include "rar_unrar_witness.manifest.hpp"
#include <cassert>
#include <iostream>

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
                            L"a./b", L"b\nline", L"café", L"a/b/c/d/e/f/g/h/i"})
        assert(!add(manifest, name, std::char_traits<wchar_t>::length(name) + 1, 1));
    assert(!add(manifest, L"unterminated", 4, 1));
    assert(manifest.wire() == exact);
    BoundedMemberManifest punctuation;
    const wchar_t readable[] = L"Folder 1/Read me, please (2).txt";
    assert(add(punctuation, readable, sizeof(readable) / sizeof(*readable), 7));
    assert(punctuation.wire() == "7:Folder 1/Read me, please (2).txt:" + hex);
    for (const auto &name : {L"folder 1/read ME, please (2).txt", L"folder 1", L"leading/ space",
                             L"trailing /space", L"outer ", L" x", L".. /x", L"line\tbreak", L"foo:bar"})
        assert(!add(punctuation, name, std::char_traits<wchar_t>::length(name) + 1, 1));
    BoundedMemberManifest firstParent;
    assert(add(firstParent, L"dir", 4, 1));
    assert(add(firstParent, L"dir-neighbor", 13, 1));
    assert(!add(firstParent, L"DIR/file", 9, 1));
    BoundedMemberManifest countBound;
    for (int i = 0; i < 32; ++i) {
        const auto name = L"member-" + std::to_wstring(i);
        assert(add(countBound, name.c_str(), name.size() + 1, 1));
    }
    assert(!add(countBound, L"one-more", 9, 1));
    BoundedMemberManifest wireBound;
    for (int i = 0; i < 20; ++i) {
        const auto name = std::wstring(126, L'a') + std::to_wstring(10 + i);
        assert(add(wireBound, name.c_str(), name.size() + 1, 207050));
    }
    const auto tooMuchWire = std::wstring(128, L'b');
    assert(!add(wireBound, tooMuchWire.c_str(), tooMuchWire.size() + 1, 207050));
    assert(wireBound.wire().size() <= 4096);
    const auto tooLong = std::wstring(129, L'a');
    assert(!add(manifest, tooLong.c_str(), tooLong.size() + 1, 1));
    std::cout << "CHUNKS_UNRAR_MANIFEST: path_and_wire_controls=pass\n";
}
