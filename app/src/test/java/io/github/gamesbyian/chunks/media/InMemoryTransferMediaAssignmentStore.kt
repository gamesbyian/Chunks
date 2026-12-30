package io.github.gamesbyian.chunks.media

class InMemoryTransferMediaAssignmentStore : TransferMediaAssignmentStore {
    private val map = LinkedHashMap<MediaTransferKey, TransferMediaAssignment>()
    @Synchronized override fun get(key: MediaTransferKey) = map[key]
    @Synchronized override fun put(a: TransferMediaAssignment) { map[a.key] = a }
    @Synchronized override fun remove(key: MediaTransferKey) { map.remove(key) }
    @Synchronized override fun clear() = map.clear()
    @Synchronized override fun all() = map.values.toList()
}
