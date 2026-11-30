// Disposable proof for the pinned 7-Zip C reader. It only knows three
// read-only descriptors and emits one fixed fixture to stdout after integrity.
#define _POSIX_C_SOURCE 200809L
#include "7z.h"
#include "7zCrc.h"

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <unistd.h>

enum { VOLUMES = 3, INPUT_LIMIT = 128 * 1024, OUTPUT_SIZE = 790000,
       MEMORY_LIMIT = 8 * 1024 * 1024 };

typedef struct {
    ISeekInStream stream;
    int files[VOLUMES];
    Int64 stops[VOLUMES];
    Int64 position;
    unsigned readMask;
} Roster;

static SRes rosterRead(ISeekInStreamPtr stream, void *buffer, size_t *size) {
    Roster *roster = (Roster *)stream;
    if (roster->position == roster->stops[VOLUMES - 1] || *size == 0) {
        *size = 0;
        return SZ_OK;
    }

    unsigned volume = 0;
    while (volume < VOLUMES && roster->position >= roster->stops[volume]) ++volume;
    if (volume == VOLUMES) return SZ_ERROR_READ;
    const Int64 begin = volume == 0 ? 0 : roster->stops[volume - 1];
    const size_t remaining = (size_t)(roster->stops[volume] - roster->position);
    const size_t wanted = *size < remaining ? *size : remaining;
    ssize_t got;
    do { got = pread(roster->files[volume], buffer, wanted, (off_t)(roster->position - begin)); }
    while (got < 0 && errno == EINTR);
    if (got <= 0) return SZ_ERROR_READ;
    *size = (size_t)got;
    roster->position += got;
    roster->readMask |= 1u << volume;
    return SZ_OK;
}

static SRes rosterSeek(ISeekInStreamPtr stream, Int64 *position, ESzSeek origin) {
    Roster *roster = (Roster *)stream;
    const Int64 total = roster->stops[VOLUMES - 1];
    Int64 base;
    switch (origin) {
        case SZ_SEEK_SET: base = 0; break;
        case SZ_SEEK_CUR: base = roster->position; break;
        case SZ_SEEK_END: base = total; break;
        default: return SZ_ERROR_PARAM;
    }
    if (*position < -base || *position > total - base) return SZ_ERROR_READ;
    roster->position = base + *position;
    *position = roster->position;
    return SZ_OK;
}

typedef union {
    max_align_t align;
    size_t bytes;
} Allocation;

typedef struct {
    ISzAlloc vtable;
    size_t limit;
    size_t used;
    size_t peak;
} Budget;

static void *budgetAlloc(ISzAllocPtr alloc, size_t size) {
    Budget *budget = (Budget *)alloc;
    if (size == 0 || size > budget->limit - budget->used ||
        sizeof(Allocation) > budget->limit - budget->used - size) return NULL;
    size += sizeof(Allocation);
    Allocation *block = malloc(size);
    if (!block) return NULL;
    block->bytes = size;
    budget->used += size;
    if (budget->used > budget->peak) budget->peak = budget->used;
    return block + 1;
}

static void budgetFree(ISzAllocPtr alloc, void *address) {
    if (!address) return;
    Budget *budget = (Budget *)alloc;
    Allocation *block = (Allocation *)address - 1;
    budget->used -= block->bytes;
    free(block);
}

static const char *admit(Roster *roster, char **args) {
    struct stat seen[VOLUMES];
    Int64 total = 0;
    for (unsigned i = 0; i < VOLUMES; ++i) {
        char *end;
        errno = 0;
        const long raw = strtol(args[i], &end, 10);
        if (errno || *args[i] == '\0' || *end || raw < 3 || raw > INT_MAX) return "descriptor-number";
        const int fd = (int)raw;
        const int flags = fcntl(fd, F_GETFL);
        if (flags < 0) return errno == EBADF ? "descriptor-closed" : "descriptor-flags";
        if ((flags & O_ACCMODE) != O_RDONLY) return "descriptor-access";
        if (fstat(fd, &seen[i])) return "descriptor-stat";
        if (!S_ISREG(seen[i].st_mode)) return "descriptor-type";
        if (seen[i].st_nlink != 0) return "descriptor-linked";
        if (seen[i].st_size <= 0 || seen[i].st_size > INPUT_LIMIT - total) return "descriptor-size";
        for (unsigned j = 0; j < i; ++j)
            if (seen[i].st_dev == seen[j].st_dev && seen[i].st_ino == seen[j].st_ino) return "descriptor-alias";
        roster->files[i] = fd;
        total += seen[i].st_size;
        roster->stops[i] = total;
    }
    return NULL;
}

static int decode(Roster *roster, size_t outputLimit, size_t memoryLimit) {
    static const UInt16 expected[] = {'p','a','y','l','o','a','d','.','b','i','n',0};
    Byte lookBuffer[8192];
    CLookToRead2 look;
    LookToRead2_CreateVTable(&look, 0);
    look.buf = lookBuffer;
    look.bufSize = sizeof(lookBuffer);
    look.realStream = &roster->stream;
    LookToRead2_INIT(&look);

    Budget budget = {{budgetAlloc, budgetFree}, memoryLimit, 0, 0};
    CSzArEx archive;
    SzArEx_Init(&archive);
    CrcGenerateTable();
    const char *phase = "header";
    SRes result = SzArEx_Open(&archive, &look.vt, &budget.vtable, &budget.vtable);
    UInt16 name[sizeof(expected) / sizeof(expected[0])];
    UInt32 block = (UInt32)-1;
    Byte *output = NULL;
    size_t allocated = 0, offset = 0, copied = 0;
    if (result == SZ_OK &&
        (archive.NumFiles != 1 || SzArEx_IsDir(&archive, 0) || SzArEx_GetFileSize(&archive, 0) != OUTPUT_SIZE ||
         !SzBitWithVals_Check(&archive.CRCs, 0) ||
         SzArEx_GetFileNameUtf16(&archive, 0, NULL) != sizeof(name) / sizeof(name[0]))) result = SZ_ERROR_ARCHIVE;
    if (result == SZ_OK) {
        phase = "manifest";
        SzArEx_GetFileNameUtf16(&archive, 0, name);
        if (memcmp(name, expected, sizeof(name)) != 0 ||
            archive.db.NumFolders != 1 || SzAr_GetFolderUnpackSize(&archive.db, 0) > outputLimit)
            result = SZ_ERROR_ARCHIVE;
    }
    if (result == SZ_OK) {
        phase = "decode";
        result = SzArEx_Extract(&archive, &look.vt, 0, &block, &output, &allocated, &offset, &copied,
            &budget.vtable, &budget.vtable);
    }
    if (result == SZ_OK && (!output || offset > allocated || copied != OUTPUT_SIZE ||
        copied > allocated - offset || copied > outputLimit ||
        roster->readMask != ((1u << VOLUMES) - 1))) result = SZ_ERROR_ARCHIVE;
    if (result == SZ_OK && (fwrite(output + offset, 1, copied, stdout) != copied || fflush(stdout)))
        result = SZ_ERROR_WRITE;
    budgetFree(&budget.vtable, output);
    SzArEx_Free(&archive, &budget.vtable);
    if (budget.used != 0) return 4;
    if (result != SZ_OK) {
        fprintf(stderr, "CHUNKS_7ZIP_REFUSED: phase=%s result=%d volumes_mask=%u\n", phase, result, roster->readMask);
        return 3;
    }
    fprintf(stderr, "CHUNKS_7ZIP_NATIVE: all_descriptors_read=true peak_allocated_bytes=%zu\n", budget.peak);
    return 0;
}

int main(int argc, char **argv) {
    if (argc != VOLUMES + 2) return 2;
    size_t limit;
    size_t memory = MEMORY_LIMIT;
    if (strcmp(argv[1], "790000") == 0) limit = OUTPUT_SIZE;
    else if (strcmp(argv[1], "789999") == 0) limit = OUTPUT_SIZE - 1;
    else if (strcmp(argv[1], "small-memory-control") == 0) {
        limit = OUTPUT_SIZE;
        memory = 256 * 1024;
    }
    else return 2;
    const struct rlimit cpu = {7, 8}, zero = {0, 0};
    if (setrlimit(RLIMIT_CPU, &cpu) || setrlimit(RLIMIT_CORE, &zero) || setrlimit(RLIMIT_FSIZE, &zero))
        return 2;
    alarm(15);
    Roster roster = {{rosterRead, rosterSeek}, {0}, {0}, 0, 0};
    const char *refused = admit(&roster, argv + 2);
    if (refused) {
        fprintf(stderr, "CHUNKS_7ZIP_REFUSED: phase=admission result=%s\n", refused);
        return 3;
    }
    return decode(&roster, limit, memory);
}
