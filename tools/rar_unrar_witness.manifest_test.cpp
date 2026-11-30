#include "rar_unrar_witness.manifest.hpp"
#include <cassert>
#include <iostream>

int main() {
    BoundedMemberManifest manifest;
    assert(manifest.add(L"vols\\bigfile.txt", 17, 205000));
    assert(manifest.add(L"vols/smallfile.txt", 19, 2050));
    const auto exact = manifest.wire();
    assert(exact == "205000:vols/bigfile.txt\n2050:vols/smallfile.txt\n");
    for (const auto &name : {L"VOLS/BigFile.TXT", L"vols", L"vols/bigfile.txt/child",
                            L"/absolute", L"C:\\drive", L"../up", L"a/../b", L"a//b", L"a/",
                            L"a./b", L"b\nline", L"café", L"a/b/c/d/e/f/g/h/i"})
        assert(!manifest.add(name, std::char_traits<wchar_t>::length(name) + 1, 1));
    assert(!manifest.add(L"unterminated", 4, 1));
    assert(manifest.wire() == exact);
    BoundedMemberManifest firstParent;
    assert(firstParent.add(L"dir", 4, 1));
    assert(firstParent.add(L"dir-neighbor", 13, 1));
    assert(!firstParent.add(L"DIR/file", 9, 1));
    BoundedMemberManifest countBound;
    for (int i = 0; i < 32; ++i) {
        const auto name = L"member-" + std::to_wstring(i);
        assert(countBound.add(name.c_str(), name.size() + 1, 1));
    }
    assert(!countBound.add(L"one-more", 9, 1));
    BoundedMemberManifest wireBound;
    for (int i = 0; i < 30; ++i) {
        const auto name = std::wstring(126, L'a') + std::to_wstring(10 + i);
        assert(wireBound.add(name.c_str(), name.size() + 1, 207050));
    }
    const auto tooMuchWire = std::wstring(128, L'b');
    assert(!wireBound.add(tooMuchWire.c_str(), tooMuchWire.size() + 1, 207050));
    assert(wireBound.wire().size() <= 4096);
    const auto tooLong = std::wstring(129, L'a');
    assert(!manifest.add(tooLong.c_str(), tooLong.size() + 1, 1));
    std::cout << "CHUNKS_UNRAR_MANIFEST: path_and_wire_controls=pass\n";
}
