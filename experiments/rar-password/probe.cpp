// Host-only fixed SharpCompress and rarfile regression cases. No arbitrary secrets, paths,
// output files, or APK code. The driver prepends the existing FD witness.
namespace {
struct Credentials {
    std::vector<unsigned char> bytes;
    DecodeCallbacks observed{appendFixtureBytes, &bytes, 0};
    const wchar_t *fixture;
    unsigned requests = 0;
    bool interrupt = false;
};

int CALLBACK withFixture(UINT msg, LPARAM user, LPARAM data, LPARAM size) {
    auto &test = *reinterpret_cast<Credentials *>(user);
    if (msg != UCM_NEEDPASSWORDW)
        return receive(msg, reinterpret_cast<LPARAM>(&test.observed), data, size);
    if (!test.fixture || !data || size <= 0 || ++test.requests > 6 ||
        std::wcslen(test.fixture) >= static_cast<size_t>(size)) return -1;
    std::wcscpy(reinterpret_cast<wchar_t *>(data), test.fixture);
    return 1;
}

int exercise(Credentials &test, bool single, bool headers) {
    auto &w = test.observed;
    w.limit = single ? 4096 : 100926;
    for (size_t i = 1; i < roster.size(); ++i) {
        const auto &name = roster[i].name;
        w.next.push_back(name);
        w.nextWide.emplace_back(name.begin(), name.end());
    }
    RAROpenArchiveDataEx open{};
    open.ArcName = const_cast<char *>(roster.front().name.c_str());
    open.OpenMode = RAR_OM_EXTRACT;
    open.UserData = reinterpret_cast<LPARAM>(&test);
    open.Callback = withFixture;
    open.MaxRuntime = 10;
    open.MaxAllocate = 128;
    open.MaxDiskWrite = 1;
    auto handle = RAROpenArchiveEx(&open);
    if (!handle) return 3;
    auto finish = [&](int status) { return RARCloseArchive(handle) == ERAR_SUCCESS ? status : 3; };
    if (single) {
        if (open.OpenResult != ERAR_SUCCESS || (open.Flags & ROADF_VOLUME) ||
            bool(open.Flags & ROADF_ENCHEADERS) != headers) return finish(3);
        const wchar_t *names[] = {L"stest1.txt", L"stest2.txt"};
        for (int i = 0; i < 2; ++i) {
            RARHeaderDataEx h{};
            if (RARReadHeaderEx(handle, &h) != ERAR_SUCCESS || w.refused ||
                std::wcsncmp(h.FileNameW, names[i], sizeof(h.FileNameW)/sizeof(wchar_t)) ||
                h.Flags != RHDF_ENCRYPTED || h.RedirType || h.UnpSizeHigh ||
                h.UnpSize != 2048 || !regularMember(h)) return finish(3);
            w.limit = (i+1)*2048;
            if (RARProcessFile(handle, RAR_TEST, nullptr, nullptr) != ERAR_SUCCESS ||
                w.refused || w.written != w.limit || !test.requests) return finish(3);
            if (i == 0 && test.interrupt) { raise(SIGKILL); return finish(3); }
        }
        RARHeaderDataEx end{};
        if (RARReadHeaderEx(handle, &end) != ERAR_END_ARCHIVE || rejected || w.refused ||
            w.written != 4096 || w.narrowSeen || w.wideSeen) return finish(3);
        return finish(0);
    }
    const unsigned required = ROADF_VOLUME | ROADF_FIRSTVOLUME | ROADF_ENCHEADERS;
    if (open.OpenResult != ERAR_SUCCESS || (open.Flags & required) != required || !test.requests)
        return finish(3);

    // Exact metadata instead of the app's ASCII-only publication manifest.
    // Directory records are verified but never created. RAR_TEST only.
    const wchar_t *names[] = {L"\u0442\u0435\u0441\u0442.txt", L"exe/test.exe", L"jpg/test.jpg", L"exe", L"jpg"};
    const unsigned lengths[] = {15498, 45056, 40372, 0, 0};
    const unsigned flags[] = {4, 6, 6, RHDF_DIRECTORY, RHDF_DIRECTORY};
    for (int i = 0; i < 5; ++i) {
        RARHeaderDataEx h{};
        if (RARReadHeaderEx(handle, &h) != ERAR_SUCCESS || w.refused ||
            std::wcsncmp(h.FileNameW, names[i], sizeof(h.FileNameW)/sizeof(wchar_t)) ||
            h.Flags != flags[i] || h.RedirType || h.UnpSizeHigh || h.UnpSize != lengths[i] ||
            (i < 3 && !regularMember(h))) return finish(3);
        const size_t before = w.written;
        w.limit = before + lengths[i];
        if (RARProcessFile(handle, i < 3 ? RAR_TEST : RAR_SKIP, nullptr, nullptr) != ERAR_SUCCESS ||
            w.refused || w.written != w.limit) return finish(3);
        if (i == 1 && test.interrupt) {
            // Simulate loss of this disposable child after two decoded members.
            // No part of an unverified output may have reached the parent.
            raise(SIGKILL);
            return finish(3);
        }
    }
    RARHeaderDataEx end{};
    if (RARReadHeaderEx(handle, &end) != ERAR_END_ARCHIVE || rejected || w.refused ||
        w.written != 100926 || w.narrowSeen != 5 || w.wideSeen != 5) return finish(3);
    return finish(0);
}
}

int main(int argc, char **argv) {
    const bool single = argc == 4;
    if (!single && argc != 8) return 2;
    const bool headers = single && std::string(argv[3]) == "headers";
    if (single && !headers && std::string(argv[3]) != "files") return 2;
    const auto password = single ? L"password" : L"test";
    struct stat pipe{};
    if (fstat(1, &pipe) || !S_ISFIFO(pipe.st_mode)) return 2;
    Credentials test{};
    if (std::string(argv[1]) == "published") test.fixture = password;
    else if (std::string(argv[1]) == "interrupt") {
        test.fixture = password;
        test.interrupt = true;
    }
    else if (std::string(argv[1]) == "incorrect") test.fixture = L"invalid";
    else if (std::string(argv[1]) != "absent") return 2;
    if (single) {
        if (!add(root + "/archive.rar", std::atoi(argv[2]), true, 4096)) return 3;
    } else for (int i = 0; i < 6; ++i) {
        const int fd = std::atoi(argv[i+2]);
        if (!add(root + "/archive.part0" + std::to_string(i+1) + ".rar", fd, true, 10240)) return 3;
    }
    if (exercise(test, single, headers) != 0) return 3;
    // Parent compares bytes only in an anonymous pipe. Never execute any member.
    const auto &bytes = test.bytes;
    return std::fwrite(bytes.data(), 1, bytes.size(), stdout) == bytes.size() ? 0 : 4;
}
