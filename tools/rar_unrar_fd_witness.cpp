// Disposable host and isolated Android experiment: exact descriptor roster at File::Open
// boundary. No production integration, output paths, or Android authority.
#define main chunks_original_path_witness_main
#include "rar_unrar_witness.cpp"
#undef main
#include <cerrno>
#include <climits>
#include <fcntl.h>
#include <signal.h>
#include <time.h>
#include <sys/stat.h>
#include <sys/resource.h>
#include <sys/mman.h>
#include <unistd.h>

namespace {
const std::string root = "/chunks-synthetic-unrar-no-fs";
struct Input { std::string name; int fd; struct stat identity; unsigned opens; };
std::vector<Input> roster;
unsigned rejected = 0;
#ifdef CHUNKS_UNRAR_JNI
int ready_pipe = -1, release_pipe = -1;
bool spin_cpu = false, grow_memory = false, limit_address_space = false, limit_kernel_cpu = false;

volatile sig_atomic_t cpu_limit_witness = -1;
rlim_t cpu_soft_seconds = 0;

// The marker records the kernel's soft-limit signal. Returning lets the
// kernel enforce the separate hard limit even if userspace keeps running.
void report_kernel_cpu_limit(int, siginfo_t *info, void *) {
    if (cpu_limit_witness < 0) return;
    const int saved = errno;
    const unsigned char marker = info != nullptr && info->si_code == SI_KERNEL ? 4 : 6;
    (void)write(cpu_limit_witness, &marker, 1);
    errno = saved;
}

bool arm_kernel_cpu_limit(int signal_fd) {
    timespec used{};
    struct rlimit previous{};
    if (signal_fd < 0 || clock_gettime(CLOCK_PROCESS_CPUTIME_ID, &used) != 0 ||
        getrlimit(RLIMIT_CPU, &previous) != 0) return false;
    if (used.tv_sec < 0 || used.tv_sec > 60) return false;
    // RLIMIT_CPU is absolute integer seconds. Arm at the first open
    // immediately before the spin, at the next CPU-second boundary.
    // Rounding up and then adding one requires almost two CPU seconds
    // before a signal on a throttled emulator.
    const auto soft = static_cast<rlim_t>(used.tv_sec) + 1;
    const struct rlimit requested{soft, soft + 1};
    if (requested.rlim_max > previous.rlim_max) return false;
    struct sigaction action{};
    action.sa_sigaction = report_kernel_cpu_limit;
    action.sa_flags = SA_SIGINFO;
    sigemptyset(&action.sa_mask);
    if (sigaction(SIGXCPU, &action, nullptr) != 0) return false;
    sigset_t signals;
    sigemptyset(&signals);
    sigaddset(&signals, SIGXCPU);
    if (sigprocmask(SIG_UNBLOCK, &signals, nullptr) != 0) return false;
    cpu_limit_witness = signal_fd;
    cpu_soft_seconds = soft;
    struct rlimit observed{};
    return setrlimit(RLIMIT_CPU, &requested) == 0 && getrlimit(RLIMIT_CPU, &observed) == 0 &&
        observed.rlim_cur == requested.rlim_cur && observed.rlim_max == requested.rlim_max;
}

// Diagnostic markers alone cannot satisfy the signal witness. They show
// whether the process accumulated kernel CPU time and if the soft limit moved.
void spin_until_kernel_cpu_limit(int signal_fd) {
    unsigned char previous = 0;
    volatile unsigned work = 0;
    for (;;) {
        work = work + 1u;
        if ((work & ((1u << 20) - 1)) != 0) continue;
        timespec used{};
        struct rlimit observed{};
        if (clock_gettime(CLOCK_PROCESS_CPUTIME_ID, &used) != 0 ||
            getrlimit(RLIMIT_CPU, &observed) != 0) continue;
        unsigned char progress = 7;
        if (used.tv_sec > 0) progress = 8;
        if (used.tv_sec >= static_cast<time_t>(cpu_soft_seconds)) progress = 9;
        if (observed.rlim_cur > cpu_soft_seconds && used.tv_sec == static_cast<time_t>(cpu_soft_seconds))
            progress = static_cast<unsigned char>(10 + used.tv_nsec / 250000000);
        if (used.tv_sec >= static_cast<time_t>(cpu_soft_seconds + 1)) progress = 14;
        if (progress > previous) {
            const ssize_t written = write(signal_fd, &progress, 1);
            if (written == 1) previous = progress;
        }
    }
}

// Disposable control. The ceiling bounds virtual address space, including
// existing mappings. Keep a small allowance for the positive allocation.
bool arm_address_space_limit(rlim_t allowance = 16u * 1024u * 1024u) {
    const long page = sysconf(_SC_PAGESIZE);
    const int fd = open("/proc/self/statm", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    char record[128]{};
    ssize_t count;
    do { count = read(fd, record, sizeof(record) - 1); } while (count < 0 && errno == EINTR);
    close(fd);
    if (page <= 0 || count <= 0 || record[0] < '1' || record[0] > '9') return false;
    char *end = nullptr;
    errno = 0;
    const auto pages = std::strtoull(record, &end, 10);
    if (errno != 0 || *end != ' ' || pages > (RLIM_INFINITY - allowance - 1) / page)
        return false;
    const rlim_t ceiling = static_cast<rlim_t>(pages) * page + allowance;
    const struct rlimit requested{ceiling, ceiling};
    struct rlimit previous{}, observed{};
    return getrlimit(RLIMIT_AS, &previous) == 0 &&
        ceiling <= previous.rlim_cur && ceiling <= previous.rlim_max &&
        setrlimit(RLIMIT_AS, &requested) == 0 && getrlimit(RLIMIT_AS, &observed) == 0 &&
        observed.rlim_cur == ceiling && observed.rlim_max == ceiling;
}

bool can_reserve_address_space(size_t size) {
    // PROT_NONE exercises virtual address space without forcing physical OOM.
    void *mapping = mmap(nullptr, size, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    return mapping != MAP_FAILED && munmap(mapping, size) == 0;
}

bool address_space_refuses_oversized_mapping() {
    constexpr size_t small = 1u * 1024u * 1024u, large = 64u * 1024u * 1024u;
    if (!can_reserve_address_space(large) || !arm_address_space_limit() ||
        !can_reserve_address_space(small)) return false;
    void *over = mmap(nullptr, large, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (over == MAP_FAILED) return errno == ENOMEM;
    munmap(over, large);
    return false;
}
#endif

bool same(const struct stat &a, const struct stat &b) {
    // A private stage is unlinked; a pinned completed payload has exactly one link.
    return a.st_dev == b.st_dev && a.st_ino == b.st_ino && a.st_size == b.st_size &&
           a.st_nlink == b.st_nlink && b.st_nlink <= 1 && S_ISREG(b.st_mode) &&
           a.st_mtim.tv_sec == b.st_mtim.tv_sec && a.st_mtim.tv_nsec == b.st_mtim.tv_nsec &&
           a.st_ctim.tv_sec == b.st_ctim.tv_sec && a.st_ctim.tv_nsec == b.st_ctim.tv_nsec;
}

bool add(const std::string &name, int fd, bool sealed = true, size_t maxBytes = 1024*1024) {
    Input in{name, fd, {}, 0};
    if (fd != -1) {
        if (fd < 3 || fstat(fd, &in.identity) != 0 ||
            !S_ISREG(in.identity.st_mode) || in.identity.st_nlink > 1 ||
            in.identity.st_size <= 0 || static_cast<uint64_t>(in.identity.st_size) > maxBytes)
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
            if (limit_address_space) {
                if (!address_space_refuses_oversized_mapping())
                    return refuse(EIO);
                marker = 5;
                do { n = write(ready_pipe, &marker, 1); } while (n < 0 && errno == EINTR);
                if (n != 1) return refuse(EIO);
                // A process with a lowered hard limit cannot restore it unprivileged.
                // Retire it after the refusal marker; ENOMEM does not kill it.
                _exit(0);
            }
            if (limit_kernel_cpu) {
                if (!arm_kernel_cpu_limit(ready_pipe)) return refuse(EIO);
                spin_until_kernel_cpu_limit(ready_pipe);
            }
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

// Shared generic staged entrypoint. No caller-controlled names or paths;
// derive only a finite canonical modern or legacy volume roster.
namespace {
struct GenericStage {
    int fd;
    size_t offset;
    size_t limit;
};
bool writeGenericStage(void *context, const unsigned char *bytes, size_t count) {
    auto &stage = *static_cast<GenericStage *>(context);
    if (count > stage.limit - stage.offset) return false;
    while (count) {
        ssize_t n;
        do { n = pwrite(stage.fd, bytes, count, static_cast<off_t>(stage.offset)); }
        while (n < 0 && errno == EINTR);
        if (n <= 0 || static_cast<size_t>(n) > count) return false;
        stage.offset += static_cast<size_t>(n);
        bytes += n;
        count -= static_cast<size_t>(n);
    }
    return true;
}

int decodeGeneric(bool legacy, size_t budget, const std::vector<int> &fds,
                  int output, bool sealed, std::string &manifest,
                  const signed char *password = nullptr, size_t length = 0) {
    struct Clear {
        ~Clear() { roster.clear(); rejected = 0; }
    } clear;
    roster.clear();
    rejected = 0;
    manifest.clear();
    constexpr size_t inputCap = reviewedMaxOutput;
    if (fds.empty() || (fds.size() == 1 && !legacy) || fds.size() > reviewedMaxVolumes || budget == 0 ||
        budget > reviewedMaxOutput || output < 3) return 3;
    struct stat sink{};
    const int flags = fcntl(output, F_GETFL);
    if (flags < 0 || (flags & O_ACCMODE) != O_WRONLY || (flags & O_APPEND) ||
        fstat(output, &sink) || !S_ISREG(sink.st_mode) || sink.st_nlink != 0 || sink.st_size != 0)
        return 3;
    size_t remaining = inputCap;
    std::vector<std::string> names;
    for (size_t i = 0; i < fds.size(); ++i) {
        if (fds[i] < 3) return 3;
        std::string name = root + "/archive";
        if (!legacy) name += ".part" + std::to_string(i + 1) + ".rar";
        else if (i == 0) name += ".rar";
        else {
            // UnRAR's legacy successor of .r99 is .s00, then .t00 and so on.
            const size_t number = i - 1;
            name += "." + std::string(1, static_cast<char>('r' + number / 100)) +
                std::string(number % 100 < 10 ? "0" : "") + std::to_string(number % 100);
        }
        if (!add(name, fds[i], sealed, remaining)) return 3;
        const auto &identity = roster.back().identity;
        if (identity.st_dev == sink.st_dev && identity.st_ino == sink.st_ino) return 3;
        remaining -= static_cast<size_t>(identity.st_size);
        names.push_back(name);
    }
    GenericStage stage{output, 0, budget};
    std::string candidate;
    const unsigned runtime = reviewedRuntimeSeconds(inputCap - remaining, budget);
    if (decodeReviewedRoster(names, budget, writeGenericStage, &stage, candidate, password, length, runtime) != 0 ||
        rejected != 0) return 3;
    for (const auto &input : roster)
        if (input.opens == 0) return 3;
    struct stat after{};
    if (fsync(output) || fstat(output, &after) || after.st_dev != sink.st_dev ||
        after.st_ino != sink.st_ino || after.st_nlink != 0 || !S_ISREG(after.st_mode) ||
        after.st_size != static_cast<off_t>(stage.offset)) return 3;
    manifest = std::move(candidate);
    return 0;
}
}

#ifndef CHUNKS_UNRAR_JNI
int main(int argc, char **argv) {
    if (argc < 5) return 2;
    const std::string kind = argv[1], limitText = argv[2];
    const bool encrypted = kind == "generic-fixture" || kind == "generic-wrong";
    if (kind == "generic-modern" || kind == "generic-legacy" || encrypted) {
        // Host witness only: output descriptor followed by ordered input descriptors.
        if (argc > 4 + static_cast<int>(reviewedMaxVolumes)) return 2;
        auto parseWide = [](const char *value) -> long long {
            char *end = nullptr;
            errno = 0;
            const long long number = std::strtoll(value, &end, 10);
            return errno || end == value || *end || number < 0 ||
                static_cast<unsigned long long>(number) > reviewedMaxOutput ? -1 : number;
        };
        auto parse = [&](const char *value) -> long {
            const long long number = parseWide(value);
            return number > INT_MAX ? -1 : static_cast<long>(number);
        };
        const long long budget = parseWide(argv[2]);
        const long output = parse(argv[3]);
        if (budget <= 0 || output < 3) return 3;
        std::vector<int> fds;
        for (int i = 4; i < argc; ++i) fds.push_back(static_cast<int>(parse(argv[i])));
        std::string manifest;
        // Only the upstream public test vector. Never accept a user password on a command line.
        const char *fixture = !encrypted ? "" : kind == "generic-fixture" ? "password" : "incorrect";
        const int status = decodeGeneric(kind == "generic-legacy" || encrypted, static_cast<size_t>(budget),
                                         fds, static_cast<int>(output), true, manifest,
                                         reinterpret_cast<const signed char *>(fixture), std::strlen(fixture));
        if (status != 0) return status;
        return std::fwrite(manifest.data(), 1, manifest.size(), stdout) == manifest.size() ? 0 : 4;
    }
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
namespace {
struct StageWriter {
    int fd;
    size_t offset;
};

bool writeStage(void *context, const unsigned char *bytes, size_t count) {
    auto &stage = *static_cast<StageWriter *>(context);
    while (count != 0) {
        ssize_t written;
        do { written = pwrite(stage.fd, bytes, count, static_cast<off_t>(stage.offset)); }
        while (written < 0 && errno == EINTR);
        if (written <= 0) return false;
        stage.offset += static_cast<size_t>(written);
        bytes += written;
        count -= static_cast<size_t>(written);
    }
    return true;
}

// Serialized fixed input roster. The staged fixtures are the modern RAR5
// and compressed RAR4 corpora. Return zero for a decoder refusal.
int decodeIsolatedRoster(JNIEnv *env, jint kind, jint budget, jintArray fds,
                         jint ready, jint release, jint mode, jint outputFd,
                         std::vector<unsigned char> &bytes, std::string *manifest = nullptr) {
    struct Clear {
        ~Clear() { roster.clear(); rejected = 0; ready_pipe = release_pipe = cpu_limit_witness = -1; spin_cpu = grow_memory = limit_address_space = limit_kernel_cpu = false; }
    } clear;
    auto unexpected = [&]() -> int {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "isolated native witness failed");
        return 0;
    };
    try {
        roster.clear();
        rejected = 0;
        const char *kinds[] = {"compressed5", "legacy4", "modern4", "modern5", "compressed4", "compressed4-legacy"};
        const char *names[][3] = {
            {"Verified.part1.rar", "Verified.part2.rar", nullptr},
            {"rar3-old.rar", "rar3-old.r00", "rar3-old.r01"},
            {"rar3-vols.part1.rar", "rar3-vols.part2.rar", "rar3-vols.part3.rar"},
            {"rar5-vols.part1.rar", "rar5-vols.part2.rar", "rar5-vols.part3.rar"}
        };
        if (kind < 0 || kind > 5 || !fds ||
            (outputFd >= 0 && (kind < 3 || mode != 0)) ||
            (kind >= 4 && outputFd < 0)) return unexpected();
        const int count = kind == 0 ? 2 : 3;
        const int expected = kind == 0 ? 1048 : kind >= 4 ? compressed4OutputBytes : 207050;
        if (env->GetArrayLength(fds) != count || (budget != expected && budget != expected-1))
            return unexpected();
        jint raw[3] = {-1,-1,-1};
        env->GetIntArrayRegion(fds, 0, count, raw);
        if (env->ExceptionCheck()) return 0;
        for (int i = 0; i < count; ++i)
            // Android disk carrier: parent closed writers; isolated UID checks
            // access, exact lengths, and writable reopen denial separately.
            if (!add(root + "/" + (kind == 5 ? compressed4LegacyVolumes[i] :
                     kind == 4 ? compressed4Volumes[i] : names[kind][i]), raw[i], false))
                return 0;
        if (raw[0] < 0) return 0;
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
        limit_kernel_cpu = mode == 6; // IsolatedInputService.STALL_FOR_KERNEL_CPU
        spin_cpu = mode == 3; // IsolatedInputService.STALL_FOR_CPU
        grow_memory = mode == 4; // IsolatedInputService.STALL_FOR_MEMORY
        limit_address_space = mode == 5; // IsolatedInputService.LIMIT_ADDRESS_SPACE
        StageWriter stage{outputFd, 0};
        struct stat outputIdentity{};
        if (outputFd >= 0) {
            const int flags = fcntl(outputFd, F_GETFL);
            if (outputFd < 3 || flags < 0 || (flags & O_ACCMODE) != O_WRONLY ||
                (flags & O_APPEND) != 0 || fstat(outputFd, &outputIdentity) != 0 ||
                !S_ISREG(outputIdentity.st_mode) || outputIdentity.st_nlink != 0 ||
                outputIdentity.st_size != 0)
                return unexpected();
            for (const auto &input : roster)
                if (input.fd >= 0 && input.identity.st_dev == outputIdentity.st_dev &&
                    input.identity.st_ino == outputIdentity.st_ino) return unexpected();
        }
        const int status = kind == 0 ? decodeFixture(root, budget, bytes) :
            decodeCorpus(root, kinds[kind], budget, bytes,
                outputFd < 0 ? nullptr : writeStage, &stage, manifest);
        if (status == 3) return 0;
        const auto written = outputFd < 0 ? bytes.size() : stage.offset;
        if (status != 0 || rejected != 0 || written != static_cast<size_t>(expected))
            return unexpected();
        if (outputFd >= 0) {
            struct stat finalIdentity{};
            if (fsync(outputFd) != 0 || fstat(outputFd, &finalIdentity) != 0 ||
                finalIdentity.st_size != expected || finalIdentity.st_nlink != 0 ||
                finalIdentity.st_dev != outputIdentity.st_dev ||
                finalIdentity.st_ino != outputIdentity.st_ino)
                return unexpected();
        }
        for (const auto &in : roster)
            if (in.fd < 0 || in.opens == 0) return unexpected();
        return expected;
    } catch (...) { return unexpected(); }
}
}

#ifndef CHUNKS_APP_RAR_WORKER
extern "C" JNIEXPORT jbyteArray JNICALL
Java_io_github_gamesbyian_chunks_unrarprobe_IsolatedInputService_decodeRoster(
    JNIEnv *env, jclass, jint kind, jint budget, jintArray fds, jint ready, jint release, jint mode) {
    std::vector<unsigned char> bytes;
    const int size = decodeIsolatedRoster(env, kind, budget, fds, ready, release, mode, -1, bytes);
    if (size == 0) return nullptr;
    jbyteArray out = env->NewByteArray(size);
    if (out) env->SetByteArrayRegion(out, 0, size, reinterpret_cast<const jbyte *>(bytes.data()));
    return out;
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_gamesbyian_chunks_unrarprobe_IsolatedInputService_decodeStage(
    JNIEnv *env, jclass, jint kind, jint budget, jintArray fds, jint outputFd) {
    if (outputFd < 3) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "invalid stage descriptor");
        return 0;
    }
    std::vector<unsigned char> unused;
    std::string manifest;
    if (decodeIsolatedRoster(env, kind, budget, fds, -1, -1, 0, outputFd, unused, &manifest) == 0)
        return nullptr;
    return env->NewStringUTF(manifest.c_str());
}

#endif

// Separate generic Binder request. No test fixture kind or expected decoded size.
static jstring decodeGenericJni(JNIEnv *env, jboolean legacy, jlong budget, jintArray fds, jint outputFd,
                                 jbyteArray password = nullptr) {
    if (!fds || budget <= 0) return nullptr;
    const auto count = env->GetArrayLength(fds);
    if (count < 1 || static_cast<size_t>(count) > reviewedMaxVolumes) return nullptr;
    try {
        struct Secret {
            jbyte bytes[64]{};
            ~Secret() {
                volatile jbyte *p = bytes;
                for (size_t i = 0; i < sizeof(bytes); ++i) p[i] = 0;
            }
        } secret;
        const jsize length = password ? env->GetArrayLength(password) : 0;
        if (length < 0 || length > 64) return nullptr;
        if (length) env->GetByteArrayRegion(password, 0, length, secret.bytes);
        if (env->ExceptionCheck()) return nullptr;
        std::vector<jint> raw(static_cast<size_t>(count));
        env->GetIntArrayRegion(fds, 0, count, raw.data());
        if (env->ExceptionCheck()) return nullptr;
        std::vector<int> inputs(raw.begin(), raw.end());
        std::string manifest;
        if (decodeGeneric(legacy == JNI_TRUE, static_cast<size_t>(budget), inputs,
                          outputFd, false, manifest, secret.bytes, static_cast<size_t>(length)) != 0) return nullptr;
        return env->NewStringUTF(manifest.c_str());
    } catch (...) { return nullptr; }
}

#ifdef CHUNKS_APP_RAR_WORKER
// CPU allowance scales with the exact descriptors and output budget handed to this one attempt.
static bool armWorkerLimits(JNIEnv *env, jlong budget, jintArray fds) {
    struct rlimit cpu{}, observed{};
    timespec used{};
    if (!fds || budget <= 0 || static_cast<uint64_t>(budget) > reviewedMaxOutput) return false;
    const auto count = env->GetArrayLength(fds);
    if (count < 1 || static_cast<size_t>(count) > reviewedMaxVolumes) return false;
    std::vector<jint> raw(static_cast<size_t>(count));
    env->GetIntArrayRegion(fds, 0, count, raw.data());
    if (env->ExceptionCheck()) return false;
    uint64_t input = 0;
    for (const jint fd : raw) {
        struct stat st{};
        if (fd < 3 || fstat(fd, &st) != 0 || st.st_size <= 0 ||
            static_cast<uint64_t>(st.st_size) > reviewedMaxOutput - input) return false;
        input += static_cast<uint64_t>(st.st_size);
    }
    if (clock_gettime(CLOCK_PROCESS_CPUTIME_ID, &used) != 0 ||
        getrlimit(RLIMIT_CPU, &cpu) != 0 || used.tv_sec < 0 || used.tv_sec > 60)
        return false;
    const rlim_t soft = static_cast<rlim_t>(used.tv_sec) + 2 +
        reviewedRuntimeSeconds(input, static_cast<uint64_t>(budget));
    const struct rlimit limit{soft, soft + 1};
    return limit.rlim_cur <= cpu.rlim_cur && limit.rlim_max <= cpu.rlim_max &&
        setrlimit(RLIMIT_CPU, &limit) == 0 && getrlimit(RLIMIT_CPU, &observed) == 0 &&
        observed.rlim_cur == limit.rlim_cur && observed.rlim_max == limit.rlim_max &&
        arm_address_space_limit(192u * 1024u * 1024u);
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_gamesbyian_chunks_LocalRarWorkerService_decodeStage(
    JNIEnv *env, jobject, jboolean legacy, jlong budget, jintArray fds, jint outputFd, jbyteArray password) {
    if (!armWorkerLimits(env, budget, fds)) return nullptr;
    return decodeGenericJni(env, legacy, budget, fds, outputFd, password);
}
#else
extern "C" JNIEXPORT jstring JNICALL
Java_io_github_gamesbyian_chunks_unrarprobe_IsolatedInputService_decodeGenericStage(
    JNIEnv *env, jclass, jboolean legacy, jint budget, jintArray fds, jint outputFd) {
    return decodeGenericJni(env, legacy, budget, fds, outputFd);
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_gamesbyian_chunks_external_IsolatedArchiveDecoderTestService_decodeStage(
    JNIEnv *env, jclass, jint budget, jintArray fds, jint outputFd) {
    return decodeGenericJni(env, JNI_FALSE, budget, fds, outputFd);
}
#endif
#endif
