// Disposable host and isolated Android experiment: exact descriptor roster at File::Open
// boundary. No production integration, output paths, or Android authority.
#define main chunks_original_path_witness_main
#include "rar_unrar_witness.cpp"
#undef main
#include <cerrno>
#include <climits>
#include <fcntl.h>
#include <sys/stat.h>
#include <sys/mman.h>
#include <unistd.h>

namespace {
const std::string root = "/chunks-synthetic-unrar-no-fs";
struct Input { std::string name; int fd; struct stat identity; unsigned opens; };
std::vector<Input> roster;
unsigned rejected = 0;
#ifdef CHUNKS_UNRAR_JNI
int ready_pipe = -1, release_pipe = -1;
bool spin_cpu = false, grow_memory = false;
#endif

bool same(const struct stat &a, const struct stat &b) {
    return a.st_dev == b.st_dev && a.st_ino == b.st_ino &&
           a.st_size == b.st_size && b.st_nlink == 0 && S_ISREG(b.st_mode);
}

bool add(const std::string &name, int fd, bool sealed = true) {
    Input in{name, fd, {}, 0};
    if (fd != -1) {
        if (fd < 3 || fstat(fd, &in.identity) != 0 ||
            !S_ISREG(in.identity.st_mode) || in.identity.st_nlink != 0 ||
            in.identity.st_size <= 0 || in.identity.st_size > 1024*1024)
            return false;
        const int flags = fcntl(fd, F_GETFL);
        if (flags < 0 || (flags & O_ACCMODE) != O_RDONLY) return false;
        // Host fixture uses kernel-sealed memory, independently read-only.
        if (sealed) {
            const int seals = fcntl(fd, F_GET_SEALS);
            if (seals < 0 || (seals & 15) != 15) return false;
        }
        for (const auto &old : roster)
            if (old.fd >= 0 && old.identity.st_dev == in.identity.st_dev &&
                old.identity.st_ino == in.identity.st_ino) return false;
    }
    roster.push_back(in);
    return true;
}
}

// The patched, separately built upstream File::Open calls ONLY this function.
// No pathname fallback even for unexpected, missing, or write-mode requests.
int chunks_probe_open(const char *name, int flags) {
    auto refuse = [](int error) { ++rejected; errno = error; return -1; };
    if (!name || (flags & O_ACCMODE) != O_RDONLY ||
        (flags & (O_CREAT | O_TRUNC | O_APPEND)) != 0) return refuse(EACCES);
    for (auto &in : roster) {
        if (in.name != name) continue;
        struct stat current{};
        if (in.fd < 0) return refuse(ENOENT);
        if (fstat(in.fd, &current) != 0 || !same(in.identity, current))
            return refuse(EACCES);
#ifdef CHUNKS_UNRAR_JNI
        // Synthetic-only rendezvous at the first admitted native open.
        // Parent holds the writer without releasing it during this test.
        if (ready_pipe >= 0) {
            unsigned char marker = 1;
            ssize_t n;
            do { n = write(ready_pipe, &marker, 1); } while (n < 0 && errno == EINTR);
            if (n != 1) return refuse(EIO);
            ready_pipe = -1;
            // Synthetic CPU-only stall; the isolated watchdog owns termination.
            if (spin_cpu) {
                volatile unsigned work = 0;
                for (;;) { work = work + 1u; }
            }
            // Synthetic fixed allocation, never derived from archive metadata.
            // Touch every page to exercise resident growth, not virtual reservation.
            constexpr size_t bytes = 64u * 1024u * 1024u;
            void *allocation = MAP_FAILED;
            if (grow_memory) {
                const long page = sysconf(_SC_PAGESIZE);
                if (page <= 0) return refuse(EIO);
                allocation = mmap(nullptr, bytes, PROT_READ | PROT_WRITE,
                                  MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
                if (allocation == MAP_FAILED) return refuse(ENOMEM);
                volatile unsigned char *p = static_cast<volatile unsigned char *>(allocation);
                for (size_t i = 0; i < bytes; i += static_cast<size_t>(page)) p[i] = 1;
            }
            do { n = read(release_pipe, &marker, 1); } while (n < 0 && errno == EINTR);
            if (allocation != MAP_FAILED) munmap(allocation, bytes);
            if (n != 1) return refuse(EIO);
        }
#endif
        int copy = fcntl(in.fd, F_DUPFD_CLOEXEC, 3);
        if (copy < 0) return refuse(EACCES);
        // This finite synchronous witness uses a shared open-file description.
        // It is NOT a concurrency-safe general reader or a production ABI.
        if (lseek(copy, 0, SEEK_SET) != 0) {
            close(copy);
            return refuse(EACCES);
        }
        ++in.opens;
        return copy;
    }
    return refuse(ENOENT);
}

#ifndef CHUNKS_UNRAR_JNI
int main(int argc, char **argv) {
    if (argc < 5) return 2;
    const std::string kind = argv[1], limitText = argv[2];
    std::vector<std::string> names;
    if (kind == "compressed5") names = {"Verified.part1.rar", "Verified.part2.rar"};
    else if (kind == "legacy4") names = {"rar3-old.rar", "rar3-old.r00", "rar3-old.r01"};
    else if (kind == "modern4") names = {"rar3-vols.part1.rar", "rar3-vols.part2.rar", "rar3-vols.part3.rar"};
    else if (kind == "modern5") names = {"rar5-vols.part1.rar", "rar5-vols.part2.rar", "rar5-vols.part3.rar"};
    else return 2;
    const bool compressed = kind == "compressed5";
    if (argc != static_cast<int>(names.size()) + 3 ||
        (compressed ? limitText != "1048" && limitText != "1047" :
                      limitText != "207050" && limitText != "207049")) return 2;
    for (size_t i = 0; i < names.size(); ++i) {
        char *end = nullptr;
        errno = 0;
        long fd = std::strtol(argv[i+3], &end, 10);
        if (errno || !end || end == argv[i+3] || *end || fd < -1 || fd > INT_MAX ||
            !add(root + "/" + names[i], static_cast<int>(fd))) {
            std::fprintf(stderr, "CHUNKS_FD_ROSTER: admission_refused\n");
            return 3;
        }
    }
    if (roster.front().fd < 0) return 3;
    // The real RAROpenArchiveEx must refuse a valid inherited archive reachable
    // via a non-rostered /proc path. This tests the patched boundary, not just
    // the callback that observes a next-volume name AFTER opening it.
    std::string alternate = "/proc/self/fd/" + std::to_string(roster.front().fd);
    RAROpenArchiveDataEx forbidden{};
    forbidden.ArcName = const_cast<char *>(alternate.c_str());
    forbidden.OpenMode = RAR_OM_EXTRACT;
    auto handle = RAROpenArchiveEx(&forbidden);
    if (handle) { RARCloseArchive(handle); return 4; }
    if (forbidden.OpenResult != ERAR_EOPEN || rejected != 1 ||
        chunks_probe_open(roster.front().name.c_str(), O_RDWR) != -1 ||
        rejected != 2) return 4;
    std::fprintf(stderr, "CHUNKS_FD_ROSTER: unlisted_open_and_write_refused\n");
    rejected = 0;
    std::vector<unsigned char> bytes;
    const size_t budget = static_cast<size_t>(std::stoul(limitText));
    const int status = compressed ? decodeFixture(root, budget, bytes) :
        decodeCorpus(root, kind, budget, bytes);
    if (status != 0) return status;
    if (rejected != 0) return 4;
    for (const auto &in : roster)
        if (in.fd < 0 || in.opens == 0) return 4;
    std::fprintf(stderr, "CHUNKS_FD_ROSTER: exact_volumes=%zu no_unlisted_open=true\n", roster.size());
    return std::fwrite(bytes.data(), 1, bytes.size(), stdout) == bytes.size() ? 0 : 4;
}

#else
// Fixed synthetic JNI request, serialized by the isolated service. No caller
// path, output path, or general-purpose decoder entrypoint.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_io_github_gamesbyian_chunks_unrarprobe_IsolatedInputService_decodeRoster(
    JNIEnv *env, jclass, jint kind, jint budget, jintArray fds, jint ready, jint release, jint mode) {
    struct Clear {
        ~Clear() { roster.clear(); rejected = 0; ready_pipe = release_pipe = -1; spin_cpu = grow_memory = false; }
    } clear;
    auto unexpected = [&]() -> jbyteArray {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "isolated native witness failed");
        return nullptr;
    };
    try {
        roster.clear();
        rejected = 0;
        const char *kinds[] = {"compressed5", "legacy4", "modern4", "modern5"};
        const char *names[][3] = {
            {"Verified.part1.rar", "Verified.part2.rar", nullptr},
            {"rar3-old.rar", "rar3-old.r00", "rar3-old.r01"},
            {"rar3-vols.part1.rar", "rar3-vols.part2.rar", "rar3-vols.part3.rar"},
            {"rar5-vols.part1.rar", "rar5-vols.part2.rar", "rar5-vols.part3.rar"}
        };
        if (kind < 0 || kind > 3 || !fds) return unexpected();
        const int count = kind == 0 ? 2 : 3;
        const int expected = kind == 0 ? 1048 : 207050;
        if (env->GetArrayLength(fds) != count || (budget != expected && budget != expected-1))
            return unexpected();
        jint raw[3] = {-1,-1,-1};
        env->GetIntArrayRegion(fds, 0, count, raw);
        if (env->ExceptionCheck()) return nullptr;
        for (int i = 0; i < count; ++i)
            // Android disk carrier: parent closed writers; isolated UID checks
            // access, exact lengths, and writable reopen denial separately.
            if (!add(root + "/" + names[kind][i], raw[i], false)) return nullptr;
        if (raw[0] < 0) return nullptr;
        std::string alternate = "/proc/self/fd/" + std::to_string(raw[0]);
        RAROpenArchiveDataEx forbidden{};
        forbidden.ArcName = const_cast<char *>(alternate.c_str());
        forbidden.OpenMode = RAR_OM_EXTRACT;
        auto handle = RAROpenArchiveEx(&forbidden);
        if (handle) { RARCloseArchive(handle); return unexpected(); }
        if (forbidden.OpenResult != ERAR_EOPEN || rejected != 1 ||
            chunks_probe_open(roster.front().name.c_str(), O_RDWR) != -1 ||
            rejected != 2) return unexpected();
        rejected = 0;
        ready_pipe = ready;
        release_pipe = release;
        spin_cpu = mode == 3; // IsolatedInputService.STALL_FOR_CPU
        grow_memory = mode == 4; // IsolatedInputService.STALL_FOR_MEMORY
        std::vector<unsigned char> bytes;
        const int status = kind == 0 ? decodeFixture(root, budget, bytes) :
            decodeCorpus(root, kinds[kind], budget, bytes);
        if (status == 3) return nullptr;
        if (status != 0 || rejected != 0 || bytes.size() != static_cast<size_t>(expected))
            return unexpected();
        for (const auto &in : roster)
            if (in.fd < 0 || in.opens == 0) return unexpected();
        jbyteArray out = env->NewByteArray(expected);
        if (out) env->SetByteArrayRegion(out, 0, expected,
            reinterpret_cast<const jbyte *>(bytes.data()));
        return out;
    } catch (...) { return unexpected(); }
}
#endif
