package io.github.gamesbyian.chunks

/**
 * Stable semantic identifiers for *enduring product capabilities*.
 *
 * Tests find a control by what it is for, not by its current wording, position or
 * which screen hosts it. A capability keeps its identifier when the UI is redesigned,
 * and the same identifier is used by every surface that offers that capability (for
 * example the local device and the authenticated-server Add forms share one source field id).
 *
 * Rules (see docs/TEST-ARCHITECTURE.md):
 * - Add an identifier only for a capability the product specification requires.
 * - Never encode copy, layout, order, environment or a screen name in an identifier.
 * - An identifier says nothing about enabled/selected/error state; tests assert that
 *   state through Compose semantics (`assertIsEnabled`, `assertIsSelected`, state
 *   description) so accessibility and test checks stay the same thing.
 * - Retiring a capability means deleting its identifier in the same change that
 *   records the requirement's replacement verification in docs/TEST-ARCHITECTURE.md.
 */
internal object ChunksSemantics {
    // Persistent root navigation (one footer row).
    const val FOOTER_TRANSFERS = "chunks.footer.transfers"
    const val FOOTER_ADD = "chunks.footer.add"
    const val FOOTER_CONNECTIONS = "chunks.footer.connections"
    const val FOOTER_OPTIONS = "chunks.footer.options"

    const val CONNECTION_ADD = "chunks.connection.add"
    /** The one verified session's "View transfers" roster action (its name says which client). */
    const val CONNECTION_VIEW_TRANSFERS = "chunks.connection.view_transfers"
    const val CONNECTION_INSPECTION_ROW = "chunks.connection.inspection.row"
    /** Submit a reviewed connection; stable across keyboard and roster layout. */
    const val CONNECTION_CONNECT = "chunks.connection.connect"
    const val PROTOCOL_OPERATIONS = "chunks.protocol.operations"
    const val PROTOCOL_RENAME = "chunks.protocol.rename"
    const val PROTOCOL_RENAME_NAME = "chunks.protocol.rename.name"
    const val PROTOCOL_RENAME_CONFIRM = "chunks.protocol.rename.confirm"
    const val PROTOCOL_PRIORITY_FILES = "chunks.protocol.priority_files"
    const val PROTOCOL_START_STOP = "chunks.protocol.start_stop"
    /** Read-only re-read of the client's list when Details controls are out of date. */
    const val PROTOCOL_REFRESH_LIST = "chunks.protocol.refresh_list"
    /** In-place status of that read: in progress or failed. */
    const val PROTOCOL_REFRESH_LIST_STATUS = "chunks.protocol.refresh_list.status"
    const val PROTOCOL_ABSENT_RECEIPTS = "chunks.protocol.absent_receipts"
    const val PROTOCOL_ABSENT_RECEIPT_CHECK = "chunks.protocol.absent_receipt_check"
    const val PROTOCOL_ABSENT_RECEIPT_RESULT = "chunks.protocol.absent_receipt_result"
    const val PROTOCOL_REMOVE = "chunks.protocol.remove"
    const val PROTOCOL_REMOVE_CONFIRM = "chunks.protocol.remove.confirm"
    const val PROTOCOL_OPERATION_STATUS = "chunks.protocol.operation_status"
    const val PROTOCOL_PEER_DIRECTIONS = "chunks.protocol.peer_directions"
    const val PROTOCOL_PEER_BANS = "chunks.protocol.peer_bans"
    const val PROTOCOL_TRACKER_STATUS = "chunks.protocol.tracker_status"
    const val PROTOCOL_SOURCES = "chunks.protocol.sources"
    const val PROTOCOL_ANNOUNCE = "chunks.protocol.announce"
    const val PROTOCOL_SWARM_HEALTH = "chunks.protocol.swarm_health"
    const val PROTOCOL_METAINFO_REVIEW = "chunks.protocol.metainfo_review"
    const val PROTOCOL_METAINFO_SHARE = "chunks.protocol.metainfo_share"
    const val PROTOCOL_MOVE = "chunks.protocol.move"
    const val PROTOCOL_MOVE_RETIRE = "chunks.protocol.move.retire"
    const val PROTOCOL_MOVE_RESUME = "chunks.protocol.move.resume"
    const val PROTOCOL_MOVE_RESUME_CONFIRM = "chunks.protocol.move.resume.confirm"
    const val PROTOCOL_MOVE_RESUME_CHECK = "chunks.protocol.move.resume.check"
    const val FULL_JOB_REMOVE = "chunks.protocol.fulljob.remove"
    const val FULL_JOB_REMOVE_CONFIRM = "chunks.protocol.fulljob.remove.confirm"
    const val CLIENT_BATCH_MOVE = "chunks.client.batch.move"
    const val CLIENT_BATCH_MOVE_CONFIRM = "chunks.client.batch.move.confirm"
    const val CLIENT_BATCH_FINISH = "chunks.client.batch.finish"
    const val CLIENT_BATCH_FINISH_CONFIRM = "chunks.client.batch.finish.confirm"
    const val PROTOCOL_MOVE_SUGGESTION = "chunks.protocol.move.suggestion"
    const val PROTOCOL_SET_LOCATION = "chunks.protocol.set_location"
    const val PROTOCOL_SET_LOCATION_FOLDER = "chunks.protocol.set_location.folder"
    const val PROTOCOL_SET_LOCATION_MOVE_FILES = "chunks.protocol.set_location.move_files"
    const val PROTOCOL_SET_LOCATION_CONFIRM = "chunks.protocol.set_location.confirm"
    const val CONNECTION_NAME = "chunks.connection.name"

    // Universal Add: one source, one submission action, one Start preference.
    const val ADD_SOURCE_FIELD = "chunks.add.source"
    /** The shared Universal Add "Open .torrent" action. */
    const val ADD_OPEN_TORRENT = "chunks.add.openTorrent"
    const val ADD_QR = "chunks.add.qr"
    /** Root of the rTorrent Add body (Save to / options / receipt for an authenticated server). */
    const val ADD_BODY_RTORRENT = "chunks.add.body.rtorrent"
    /** Root of the Transmission/qBittorrent/Deluge Add body. */
    const val ADD_BODY_PROTOCOL = "chunks.add.body.protocol"
    const val ADD_SUBMIT = "chunks.add.submit"
    const val ADD_VIEW_TRANSFER = "chunks.add.viewTransfer"
    const val ADD_BACK_TO_TRANSFERS = "chunks.add.backToTransfers"
    const val ADD_ANOTHER = "chunks.add.another"
    const val TRANSFERS_ADD_RECEIPT = "chunks.transfers.addReceipt"
    const val TRANSFERS_ADD_REVIEW = "chunks.transfers.addReview"
    /** In-place remote Add status: submitting, verified, refused or uncertain. */
    const val ADD_REMOTE_OPERATION_STATUS = "chunks.add.remote.operationStatus"
    /** Read-only exact-hash status check of an unresolved Add; never a second write. */
    const val ADD_CHECK_STATUS = "chunks.add.checkStatus"
    const val ADD_FOREIGN_PARTIAL = "chunks.add.foreign_partial"
    /** Per-server opt-in for remote Smart Seeding rules (default off). */
    const val SEEDING_REMOTE_ENFORCEMENT = "chunks.seeding.remoteEnforcement"
    const val ADD_ORIGINAL_HANDLING = "chunks.add.original_handling"
    /** Read-only effective policy line on Add; the choice itself lives in Options. */
    const val ADD_ORIGINAL_HANDLING_SUMMARY = "chunks.add.original_handling.summary"
    const val OPTIONS_ADD_AND_FILES = "chunks.options.add_and_files"
    const val REMOTE_FOLDER_NEW_DISABLED = "chunks.remote_folder.new.disabled"
    const val REMOTE_FOLDER_RENAME_UNAVAILABLE = "chunks.remote_folder.rename.unavailable"
    const val ADD_FILE_CHOICE = "chunks.add.file_choice"
    /** Prefix; suffixed with ".<metainfo index>": one reviewed file's Add-time priority. */
    const val ADD_FILE_PRIORITY = "chunks.add.file_priority"
    const val ADD_ORIGINAL_DELETE_PROMPT = "chunks.add.original_delete.prompt"
    const val ADD_ORIGINAL_DELETE_CONFIRM = "chunks.add.original_delete.confirm"
    const val ADD_FOREIGN_PARTIAL_REUSE = "chunks.add.foreign_partial.reuse"
    const val DETAILS_FOREIGN_PARTIAL = "chunks.details.foreign_partial"
    const val DETAILS_FOREIGN_PARTIAL_REUSE = "chunks.details.foreign_partial.reuse"
    const val DETAILS_MOVED_FOLDER = "chunks.details.moved_folder"
    const val DETAILS_MOVED_FOLDER_FIND = "chunks.details.moved_folder.find"
    const val DETAILS_MOVED_FOLDER_CANDIDATE = "chunks.details.moved_folder.candidate"
    const val DETAILS_MOVED_FOLDER_CONFIRM = "chunks.details.moved_folder.confirm"
    const val DETAILS_MOVED_FOLDER_OUTCOME = "chunks.details.moved_folder.outcome"
    const val DETAILS_ARCHIVE_PASSWORD = "chunks.details.archive_password"
    const val DETAILS_ARCHIVE_CLEANUP = "chunks.details.archive_cleanup"
    const val DETAILS_ARCHIVE_CLEANUP_CHECK = "chunks.details.archive_cleanup.check"
    const val DETAILS_ARCHIVE_CLEANUP_DELETE = "chunks.details.archive_cleanup.delete"
    const val DETAILS_ARCHIVE_CLEANUP_CONFIRM = "chunks.details.archive_cleanup.confirm"
    const val DETAILS_ARCHIVE_CLEANUP_OUTCOME = "chunks.details.archive_cleanup.outcome"
    const val DETAILS_RELOCATE = "chunks.details.relocate"
    const val DETAILS_RELOCATE_CHOOSE = "chunks.details.relocate.choose"
    const val DETAILS_RELOCATE_PLACE = "chunks.details.relocate.place"
    const val DETAILS_RELOCATE_CONFIRM = "chunks.details.relocate.confirm"
    const val DETAILS_RELOCATE_CANCEL = "chunks.details.relocate.cancel"
    const val DETAILS_RELOCATE_OUTCOME = "chunks.details.relocate.outcome"
    const val DETAILS_RELOCATE_REMOVE = "chunks.details.relocate.remove"
    const val DETAILS_RELOCATE_REMOVE_CONFIRM = "chunks.details.relocate.remove.confirm"
    const val DETAILS_LOCAL_RECHECK = "chunks.details.local.recheck"
    const val DETAILS_LOCAL_FILES = "chunks.details.local.files"
    const val DETAILS_LOCAL_REACHABILITY = "chunks.details.local.reachability"
    const val DETAILS_LOCAL_PEERS = "chunks.details.local.peers"
    const val DETAILS_LOCAL_SUPER_SEEDING = "chunks.details.local.super-seeding"
    const val CREATE_HYBRID = "chunks.create.hybrid"
    const val CREATE_V2_ONLY = "chunks.create.v2Only"
    const val CREATE_V1 = "chunks.create.v1"
    const val DETAILS_LOCAL_SUPER_SEEDING_TOGGLE = "chunks.details.local.super-seeding.toggle"
    const val DETAILS_LOCAL_UPLOAD_ONLY = "chunks.details.local.upload-only"
    const val DETAILS_LOCAL_UPLOAD_ONLY_TOGGLE = "chunks.details.local.upload-only.toggle"
    const val DETAILS_LOCAL_DISCOVERY = "chunks.details.local.discovery"
    const val DETAILS_LOCAL_DISCOVERY_DHT = "chunks.details.local.discovery.dht"
    const val DETAILS_LOCAL_DISCOVERY_LSD = "chunks.details.local.discovery.lsd"
    const val DETAILS_LOCAL_DISCOVERY_PEX = "chunks.details.local.discovery.pex"
    const val DETAILS_LOCAL_TRACKER_LIST = "chunks.details.local.tracker_list"
    const val DETAILS_LOCAL_TRACKER_LIST_REFRESH = "chunks.details.local.tracker_list.refresh"
    const val DETAILS_LOCAL_BROWSER_SHARING = "chunks.details.local.browser_sharing"
    const val DETAILS_LOCAL_SHARE_MODE = "chunks.details.local.share_mode"
    const val DETAILS_LOCAL_SHARE_MODE_ENTER = "chunks.details.local.share_mode.enter"
    const val DETAILS_LOCAL_SHARE_MODE_EXIT = "chunks.details.local.share_mode.exit"
    const val DETAILS_LOCAL_SSL_CERTIFICATE = "chunks.details.local.ssl_certificate"
    const val DETAILS_LOCAL_SSL_CERTIFICATE_INSTALL = "chunks.details.local.ssl_certificate.install"
    const val DETAILS_LOCAL_BROWSER_SHARING_ADDRESS = "chunks.details.local.browser_sharing.address"
    const val DETAILS_LOCAL_BROWSER_SHARING_START = "chunks.details.local.browser_sharing.start"
    const val DETAILS_LOCAL_BROWSER_SHARING_STOP = "chunks.details.local.browser_sharing.stop"
    const val DETAILS_LOCAL_TRACKER_LIST_ANNOUNCE = "chunks.details.local.tracker_list.announce"
    const val DETAILS_LOCAL_TRACKER_LIST_SCRAPE = "chunks.details.local.tracker_list.scrape"
    const val DETAILS_LOCAL_TRACKER_LIST_REMOVE = "chunks.details.local.tracker_list.remove"
    const val DETAILS_LOCAL_TRACKER_LIST_REMOVE_CONFIRM = "chunks.details.local.tracker_list.remove.confirm"
    const val DETAILS_LOCAL_TRACKER_LIST_ADDRESS = "chunks.details.local.tracker_list.address"
    const val DETAILS_LOCAL_TRACKER_LIST_ADD = "chunks.details.local.tracker_list.add"
    const val DETAILS_LOCAL_WEB_SEEDS = "chunks.details.local.web_seeds"
    const val DETAILS_LOCAL_WEB_SEEDS_REFRESH = "chunks.details.local.web_seeds.refresh"
    const val DETAILS_LOCAL_WEB_SEEDS_REMOVE = "chunks.details.local.web_seeds.remove"
    const val DETAILS_LOCAL_WEB_SEEDS_REMOVE_CONFIRM = "chunks.details.local.web_seeds.remove_confirm"
    const val DETAILS_LOCAL_WEB_SEEDS_ADDRESS = "chunks.details.local.web_seeds.address"
    const val DETAILS_LOCAL_WEB_SEEDS_ADD = "chunks.details.local.web_seeds.add"
    const val DETAILS_LOCAL_COUNTERS = "chunks.details.local.counters"
    const val DETAILS_LOCAL_COUNTERS_REFRESH = "chunks.details.local.counters.refresh"
    const val DETAILS_LOCAL_PREVIEW = "chunks.details.local.preview"
    const val DETAILS_LOCAL_METAINFO_REVIEW = "chunks.details.local.metainfo-review"
    const val DETAILS_LOCAL_METAINFO_SHARE = "chunks.details.local.metainfo-share"
    const val DETAILS_RTORRENT_METAINFO_REVIEW = "chunks.details.rtorrent.metainfo-review"
    const val DETAILS_LOCAL_REMOVE = "chunks.details.local.remove"
    const val DETAILS_LOCAL_REMOVE_DATA = "chunks.details.local.remove-data"
    const val DETAILS_LOCAL_OUTCOME = "chunks.details.local.outcome"
    const val DETAILS_LOCAL_TRACKERS = "chunks.details.local.trackers"
    const val DETAILS_REMOTE_RECHECK = "chunks.details.remote.recheck"
    const val REMOTE_RECHECK_STATUS = "chunks.remote.recheck.status"
    /** Exact Add-draft artwork choice, independent of its disclosure label. */
    const val ADD_ARTWORK_CHOICE = "chunks.add.artwork-choice"
    const val ADD_START_PREFERENCE = "chunks.add.start-preference"
    /** Inline Add-to choice for this device. Selected state is a Compose semantic. */
    const val ADD_TARGET_DEVICE = "chunks.add.target.device"
    /** Inline Add-to choice for the one authenticated remote profile. */
    const val ADD_TARGET_REMOTE = "chunks.add.target.remote"
    /** The always-visible row of per-environment show/hide toggles above Transfers. */
    const val TRANSFERS_ROW_DETAILS = "chunks.transfers.rowDetails"
    const val TRANSFERS_SEARCH = "chunks.transfers.search"
    const val TRANSFERS_ENVIRONMENT_TOGGLES = "chunks.transfers.environmentToggles"
    /** Search-adjacent disclosure for existing filter, sort and grouping controls. */
    const val TRANSFERS_FILTER_SORT = "chunks.transfers.filterSort"
    /** Search-adjacent disclosure for existing exact-job batch review. */
    const val TRANSFERS_BATCH_TOOLS = "chunks.transfers.batchTools"
    /** An expanded Transfers row's quick operations (Start/Stop). */
    const val TRANSFER_ROW_QUICK_CONTROLS = "chunks.transfers.row.quickControls"
    /** Remote Add effective Save to status (custom, saved default, rTorrent default or why none). */
    const val ADD_REMOTE_SAVE_TO = "chunks.add.remote.saveTo"
    /** Remote Add "Always use this folder on this server" (saved per-account default). */
    const val ADD_REMOTE_SAVE_DEFAULT = "chunks.add.remote.saveDefault"
    /** Observable pending/settled state for the existing exact-server removal control. */
    const val REMOTE_REMOVAL_STATUS = "chunks.remote.removal.status"

    /** Canonical list surface; its screen name is semantic, without a redundant visible title. */
    /** Remove, its two outcomes and its result, the same in a list row and in Details. */
    const val TRANSFER_REMOVE = "chunks.transfer.remove"
    const val TRANSFER_REMOVE_KEEP = "chunks.transfer.remove.keep-files"
    const val TRANSFER_REMOVE_DATA = "chunks.transfer.remove.with-data"
    const val TRANSFER_REMOVE_RESULT = "chunks.transfer.remove.result"
    const val TRANSFERS_REFRESH = "chunks.transfers.refresh"
    const val ACTIVITY_STRIP = "chunks.activity.strip"
    const val MODAL = "chunks-modal"
    const val MODAL_CLOSE = "chunks-modal-close"
    const val MODAL_APPLY = "chunks-modal-apply"
    const val DETAILS_NAME = "details-name"
    const val DETAILS_IDENTIFICATION = "details-identification"
    const val DETAILS_ARTWORK = "details-artwork"
    const val DETAILS_COLLECTIONS = "details-collections"
    const val DETAILS_MEDIA = "details-media"
    const val TRANSFERS_SCREEN = "chunks.transfers.screen"
    const val DETAILS_SCREEN = "chunks.details.screen"

    // First-install Welcome.
    const val WELCOME_HEADING = "chunks.welcome.heading"
    const val WELCOME_ADD = "chunks.welcome.add"
    const val WELCOME_CONNECTIONS = "chunks.welcome.connections"
}
