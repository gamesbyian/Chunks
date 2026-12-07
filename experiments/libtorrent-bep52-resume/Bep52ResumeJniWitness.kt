package io.github.gamesbyian.chunks.rpc
import io.github.gamesbyian.chunks.engine.LocalResumeIdentity
import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.TcpEndpoint
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.load_torrent_limits
import org.libtorrent4j.swig.session
import org.libtorrent4j.swig.session_params
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.torrent_status

private const val CHECK_LIMIT = 15_000_000_000L
private val referenceFixtures = File("app/src/test/resources/bep52")

private fun await(description: String, ready: () -> Boolean) {
    val end = System.nanoTime() + CHECK_LIMIT
    while (System.nanoTime() < end) {
        if (ready()) return
        Thread.sleep(20)
    }
    error(description + " did not complete")
}

private fun newSession(): session {
    val settings = settings_pack()
    settings.set_str(settings_pack.string_types.listen_interfaces.swigValue(), "127.0.0.1:0")
    for (key in listOf(settings_pack.bool_types.enable_dht, settings_pack.bool_types.enable_lsd,
            settings_pack.bool_types.enable_upnp, settings_pack.bool_types.enable_natpmp)) {
        settings.set_bool(key.swigValue(), false)
    }
    val params = session_params(settings)
    params.set_posix_disk_io_constructor()
    return session(params)
}

private fun register(client: session, params: AddTorrentParams): TorrentHandle {
    params.setFlags(params.flags.or_(TorrentFlags.PAUSED).and_(TorrentFlags.AUTO_MANAGED.inv()))
    val error = error_code()
    val handle = TorrentHandle(client.add_torrent(params.swig(), error))
    check(error.value() == 0 && handle.isValid && handle.flags.and_(TorrentFlags.PAUSED).non_zero())
    return handle
}

private fun input(definition: File, place: File): AddTorrentParams {
    val error = error_code()
    val params = AddTorrentParams(libtorrent.load_torrent_file(definition.absolutePath, error, load_torrent_limits()))
    check(error.value() == 0)
    params.setSavePath(place.absolutePath)
    return params
}

private fun checkSparseRoundTrip(format: String, root: File, fixed: Boolean) {
    val definition = File(referenceFixtures, "$format.torrent")
    val expected = TorrentMetainfoReader.inspectV2(definition.readBytes()).identity
    val params = input(definition, root)
    check(LocalResumeIdentity.verifyLegacyDefinition(params, expected) == expected)
    val packed = libtorrent.write_resume_data_buf_ex(params.swig())
    val error = error_code()
    val decoded = AddTorrentParams(libtorrent.read_resume_data_ex(packed, error))
    check(error.value() == 0 && LocalResumeIdentity.read(requireNotNull(decoded.torrentInfo)) == expected)
    val layerExport = LocalResumeIdentity.verifyLegacyDefinition(decoded, expected) == expected
    check(layerExport == fixed)
    println("$format full_identity=verified sparse_layer_export=$layerExport")
}

private fun checkStopped(handle: TorrentHandle, complete: Boolean): Int {
    handle.forceRecheck()
    handle.resume()
    handle.setFlags(TorrentFlags.STOP_WHEN_READY)
    var progress = 0
    await("exact cold stopped recheck") {
        val state = handle.status(true)
        progress = state.progressPpm()
        val phase = handle.swig().status().getState()
        state.isSeeding == complete && (progress == 1_000_000) == complete &&
            phase != torrent_status.state_t.checking_files && phase != torrent_status.state_t.checking_resume_data &&
            handle.flags.and_(TorrentFlags.PAUSED).non_zero() &&
            !handle.flags.and_(TorrentFlags.STOP_WHEN_READY).non_zero()
    }
    return progress
}

private fun exercise(format: String, root: File) {
    val firstBytes = "abc".toByteArray()
    val secondBytes = ByteArray(65537) { (it % 251).toByte() }
    val seedPlace = File(root, "seed").apply { check(mkdirs()) }
    val leecherPlace = File(root, "leech").apply { check(mkdirs()) }
    File(seedPlace, "fixture").apply { check(mkdirs()) }
    File(seedPlace, "fixture/a.bin").writeBytes(firstBytes)
    File(seedPlace, "fixture/b.bin").writeBytes(secondBytes)
    val definition = if (format == "v1") File(root, "v1.torrent").apply {
        val native = TorrentBuilder().path(File(seedPlace, "fixture")).pieceSize(32_768)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        writeBytes(native)
    } else File(referenceFixtures, "$format.torrent")
    val expected = if (format == "v1") TorrentIdentity(TorrentMetainfoReader.preview(definition.readBytes()).infoHashV1, null)
        else TorrentMetainfoReader.inspectV2(definition.readBytes()).identity

    val seedSession = newSession()
    val leechSession = newSession()
    val packed = try {
        val seed = register(seedSession, input(definition, seedPlace))
        seed.resume()
        await("exact seeder verification") { seed.status(true).isSeeding && seedSession.listen_port() > 0 }
        val params = input(definition, leecherPlace)
        params.peers(listOf(TcpEndpoint("127.0.0.1", seedSession.listen_port())))
        val leech = register(leechSession, params)
        check(LocalResumeIdentity.read(requireNotNull(leech.torrentFile())) == expected)
        leech.resume()
        await("verified download from the loopback seeder") { leech.status(true).isSeeding }
        leech.pause()
        await("read back exact downloaded bytes") {
            val a = File(leecherPlace, "fixture/a.bin")
            val b = File(leecherPlace, "fixture/b.bin")
            a.isFile && b.isFile && a.readBytes().contentEquals(firstBytes) && b.readBytes().contentEquals(secondBytes)
        }
        await("seeder payload upload evidence") { seed.status(true).totalPayloadUpload() >= firstBytes.size + secondBytes.size }
        libtorrent.write_resume_data_buf_ex(leech.swig().get_resume_data(TorrentHandle.SAVE_INFO_DICT))
    } finally {
        leechSession.delete()
        seedSession.delete()
    }

    val readError = error_code()
    val restored = AddTorrentParams(libtorrent.read_resume_data_ex(packed, readError))
    check(readError.value() == 0 && restored.savePath == leecherPlace.absolutePath)
    check(LocalResumeIdentity.read(requireNotNull(restored.torrentInfo)) == expected)
    check(LocalResumeIdentity.verifyLegacyDefinition(restored, expected) == expected)
    val coldSession = newSession()
    try {
        val handle = register(coldSession, restored)
        check(checkStopped(handle, complete = true) == 1_000_000)
        check(File(leecherPlace, "fixture/a.bin").readBytes().contentEquals(firstBytes))
        val changed = File(leecherPlace, "fixture/b.bin")
        check(changed.readBytes().contentEquals(secondBytes))
        val originalTime = Files.getLastModifiedTime(changed.toPath())
        RandomAccessFile(changed, "rw").use { it.write(secondBytes[0].toInt() xor 1) }
        Files.setLastModifiedTime(changed.toPath(), originalTime)
        check(changed.length() == secondBytes.size.toLong() && Files.getLastModifiedTime(changed.toPath()) == originalTime)
        val corruptProgress = checkStopped(handle, complete = false)
        check(corruptProgress in 0..999_999)
        println("$format loopback=verified full_identity=verified cold_stopped_ppm=1000000 " +
            "exact_payload_bytes=65540 same_size_and_mtime_corrupt_ppm=$corruptProgress")
    } finally {
        coldSession.delete()
    }
}

fun main(args: Array<String>) {
    val variant = args.singleOrNull()
    require(variant in setOf("stock", "candidate")) { "Select the stock or candidate JNI witness" }
    val root = Files.createTempDirectory("chunks-e1-peer-").toFile()
    try {
        for (format in listOf("v2", "hybrid")) checkSparseRoundTrip(format, root, fixed = variant == "candidate")
        if (variant == "candidate") for (format in listOf("v1", "v2", "hybrid")) exercise(format, File(root, format))
    } finally {
        root.deleteRecursively()
    }
}
