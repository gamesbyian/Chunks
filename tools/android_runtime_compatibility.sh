#!/usr/bin/env bash
# Run the same installed cases and APK bytes on disposable API 35 and 37 guests.
set -euo pipefail

pkg=io.github.gamesbyian.chunks
expected_api="${CHUNKS_RUNTIME_API:?}"
case "$expected_api" in 35|37) ;; *) exit 2 ;; esac
scope="${CHUNKS_RUNTIME_SCOPE:-smoke}"
case "$scope" in smoke|storage|remote|resume-death|e1-registration|reviewed-qbit-queue|reviewed-deluge-queue|remote-piece-maps|media-manager-read-only|media-manager-import|additional-client-inspection|bitcomet-inspection|archive-family|saved-views|archive-and-saved-views|local-observations|local-observations-and-e1|local-observations-e1-and-archives|metered-budget|reviewed-aria2-queue|reviewed-biglybt-queue|reviewed-additional-client-queues|browser-sharing|cross-seed-copy|ssl-torrent|secret-input|sftp-delivery|local-intake|plex-batch|local-layout) ;; *) exit 2 ;; esac
[[ "${ANDROID_SERIAL:-}" =~ ^emulator-[0-9]+$ ]]
[[ "$(timeout 10s adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]]
api="$(timeout 10s adb shell getprop ro.build.version.sdk | tr -d '\r\n')"
[[ "$api" == "$expected_api" ]]
[[ "$(timeout 10s adb shell getprop ro.product.cpu.abi | tr -d '\r\n')" == x86_64 ]]
source_sha="$(git rev-parse HEAD)"
source_tree="$(git rev-parse HEAD^{tree})"
[[ "$source_sha" == "${GITHUB_SHA:?}" ]]

out="${RUNNER_TEMP:?}/chunks-runtime-compatibility"
mkdir -p "$out"
scratch="$(mktemp -d)"
trap 'rm -rf -- "$scratch"' EXIT
revision="$(sed -n 's/^Pkg.Revision[[:space:]]*=[[:space:]]*//p' \
    "${ANDROID_HOME:?}/system-images/android-${CHUNKS_RUNTIME_IMAGE:?}/google_apis/x86_64/source.properties")"
[[ "$revision" =~ ^[0-9]+(\.[0-9]+)*$ ]]
printf 'CHUNKS_RUNTIME: api=%s abi=x86_64 image_revision=%s commit=%s tree=%s run=%s attempt=%s\n' \
    "$api" "$revision" "$source_sha" "$source_tree" "${GITHUB_RUN_ID:?}" "${GITHUB_RUN_ATTEMPT:?}" \
    | tee "$out/installed-identity.txt"

install_and_verify() {
    local package="$1" apk="$2" reply path identity
    reply="$(timeout --kill-after=5s 120s adb install "$apk" 2>&1)" || return 1
    [[ "$(grep -Fxc Success <<< "${reply//$'\r'/}")" == 1 ]] || return 1
    if grep -qiE '(^|[[:space:]])Failure|INSTALL_(FAILED|PARSE_FAILED)_' <<< "$reply"; then
        return 1
    fi
    path="$(timeout 15s adb shell pm path "$package" | tr -d '\r\n')" || return 1
    [[ "$path" =~ ^package:/data/app/[a-zA-Z0-9_./+=~-]+/base\.apk$ ]] || return 1
    identity="$(timeout --kill-after=5s 90s bash tools/verify_installed_apk_bytes.sh \
        "$apk" "${path#package:}" "$scratch/installed.apk")" || return 1
    printf 'package=%s %s\n' "$package" "$identity" | tee -a "$out/installed-identity.txt"
}

install_and_verify "$pkg" app/build/outputs/apk/debug/app-debug.apk
install_and_verify "$pkg.test" app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
version="$(timeout 15s adb shell dumpsys package "$pkg" | tr -d '\r' | sed -n 's/^[[:space:]]*versionName=//p')"
if [[ "$version" != "0.1.0-dev+${source_sha:0:12}" ]]; then
    echo 'CHUNKS_RUNTIME: installed version did not identify the exact source' >&2
    exit 1
fi
printf 'version=%s\n' "$version" | tee -a "$out/installed-identity.txt"
printf 'scope=%s\n' "$scope" | tee -a "$out/installed-identity.txt"

if [[ "$scope" == reviewed-aria2-queue || "$scope" == reviewed-additional-client-queues ]]; then
    mkdir -p "$out/aria2-queue"
    python3 experiments/remote-client-expansion/aria2_installed_queue.py /usr/bin/aria2c \
        bash tools/installed_aria2_queue_case.sh "$out/aria2-queue" "$scratch"
fi
if [[ "$scope" == reviewed-biglybt-queue || "$scope" == reviewed-additional-client-queues ]]; then
    if [[ "$scope" == reviewed-additional-client-queues ]]; then
        timeout 15s adb shell pm clear --user 0 "$pkg" | tr -d '\r' | grep -Fx Success
    fi
    fixture="$RUNNER_TEMP/chunks-biglybt-fixture"
    mkdir -p "$out/biglybt-inspection" "$out/biglybt-queue"
    python3 experiments/biglybt-app-inventory/run.py "$fixture/BiglyBT.jar" "$fixture/xmwebui.zip" \
        bash tools/installed_biglybt_inspection_case.sh "$out/biglybt-inspection" "$scratch"
    timeout 15s adb shell pm clear --user 0 "$pkg" | tr -d '\r' | grep -Fx Success
    python3 experiments/biglybt-app-inventory/queue_installed.py "$fixture/BiglyBT.jar" "$fixture/xmwebui.zip" \
        bash tools/installed_biglybt_queue_case.sh "$out/biglybt-queue" "$scratch"
fi
if [[ "$scope" == bitcomet-inspection || "$scope" == reviewed-additional-client-queues ]]; then
    if [[ "$scope" == reviewed-additional-client-queues ]]; then
        timeout 15s adb shell pm clear --user 0 "$pkg" | tr -d '\r' | grep -Fx Success
    fi
    mkdir -p "$out/bitcomet-inspection"
    python3 experiments/remote-client-expansion/bitcomet_vendor_fixture.py "$RUNNER_TEMP/bitcomet-vendor.deb" \
        bash tools/installed_bitcomet_inspection_case.sh "$out/bitcomet-inspection" "$scratch"
fi
case "$scope" in
    bitcomet-inspection|reviewed-aria2-queue|reviewed-biglybt-queue|reviewed-additional-client-queues) exit 0 ;;
esac
if [[ "$scope" == additional-client-inspection ]]; then
    bash tools/installed_additional_client_inspection.sh "$out" "$scratch"
    exit
fi
if [[ "$scope" == media-manager-read-only ]]; then
    for manager in Sonarr Radarr; do
        python3 experiments/media-manager-connection/run.py "$manager" \
            bash tools/installed_media_manager_case.sh "$out" "$scratch"
    done
    exit
fi
if [[ "$scope" == media-manager-import ]]; then
    for manager in Sonarr Radarr; do
        CHUNKS_MANAGER_IMPORT=1 python3 experiments/media-manager-connection/run.py "$manager" \
            bash tools/installed_media_manager_case.sh "$out" "$scratch"
    done
    exit
fi

cases=(
    'InstalledOpenWithHandoffInstrumentedTest#openWithDataOnlyUsesAndroidResolvedMimeAndRetainsTheExactReview'
    'InstalledOpenWithHandoffInstrumentedTest#conflictingOpenWithClipDataCannotReplaceTheRetainedReview'
    'InstalledCreateShareHandoffInstrumentedTest#installedCreateReadsARealFolderAndSharesOnlyVerifiedAlignedMetainfo'
    'LocalPeerListeningPortInstrumentedTest#savedPortAppliesOnNextEngineStartAndTheLiveSocketStaysOnItsReadBackPort'
    'LocalTorrentEngineInstrumentedTest#androidNativeEngineDownloadsAndSeedsRealBytesOverLoopback'
    'LocalTorrentEngineInstrumentedTest#freshNativeSessionFinishesInterruptedRemoveWithoutTouchingOtherTransfer'
    'LocalFileInspectionInstrumentedTest#canonicalLocalDetailsInspectsRealCompletedNativeFileWithoutChangingSeedingBytes'
    'InstalledSevenZipSaveTest#detailsVerifiesAndPublishesOneExactEncryptedMemberWithoutReplay'
    'LocalNestedZipWitnessTest#savingOneNestedFileRequiresReviewAndKeepsTheOriginalAndExactReceipt'
    'InstalledTransferDisplayPortabilityTest#transfersCopiesPresentationOnlyAndAppliesItAfterAnExactReview'
    'InstalledLocalMediaChoiceTest#canonicalFilesInspectsTheSelectedCompletedMp4AndDropsItsDetailsAfterScopeRevocation'
)
if [[ "$scope" == archive-family || "$scope" == archive-and-saved-views || "$scope" == local-observations-e1-and-archives ]]; then
    cases+=(
        'InformationClipboardInstrumentedTest#editableComposeFieldKeepsCopyAndEditing'
        'LocalNestedZipWitnessTest#nestedReviewChecksActualChildBytesAndLeavesItsAndroidDocumentUntouched'
        'LocalNestedZipWitnessTest#nestedTraversalAndGlobalDepthRemainReadOnlyRefusals'
        'LocalNestedZipWitnessTest#reviewedNestedSetPublishesOnlyExplicitFilesAndRefusesReplay'
        'LocalNestedZipWitnessTest#stopButtonCancelsWhileTheExactSourceDocumentIsHeld'
        'LocalMultiZipMediaStoreExportInstrumentedTest#checkedMediaAndSubtitleRowsKeepExactBytesMimeAndCompletedJournal'
        'InstalledSevenZipSaveTest#detailsPublishesOnlyTheExplicitlySelectedMemberOfAnEncryptedSolidArchive'
        'LocalSevenZipWorkerInstrumentedTest#isolatedWorkerThatMissesItsReplyAllowanceCannotPublishALateResult'
        'InstalledPlexNamedLibraryCopyTest#reviewedNamePublishesOneVerifiedCopyAndOldRegistrationCannotPublishAgain'
    )
fi
if [[ "$scope" == saved-views || "$scope" == archive-and-saved-views || "$scope" == local-observations-e1-and-archives ]]; then
    cases+=('InstalledPinnedTransferViewsTest#mainTransfersPinsAndReopensTheExactViewAtLargeText')
fi
if [[ "$scope" == storage ]]; then
    cases+=(
        'LocalOwnedAddFolderInstrumentedTest#aFolderNameCannotLeaveTheLocalAppOwnedDownloadRoot'
        'LocalPublicDownloadsPlaceInstrumentedTest#nativeEngineWritesResumesAndSeedsFromPublicChunksDownloads'
        'LocalPublicDownloadsPlaceInstrumentedTest#twoCheckedHashesCannotReserveOneEmptyPublicDownloadsBackingPath'
        'LocalPayloadAccessInstrumentedTest#nativeCompletedFileProviderSupportsSeekAndRefusesWritesSubstitutionAndRevocation'
        'RemoteFileHandoffInstrumentedTest#aRemoteFileSeeksThroughOneGrantRefusesChangedBytesAndSavesAVerifiedCopy'
        'IntegratedOwnedStorageBoundariesInstrumentedTest#readOnlyZipAndBothPrivateShareProvidersPreserveTheirSources'
        'IntegratedOwnedStorageBoundariesInstrumentedTest#existingProviderDocumentSurvivesSaveRefusalAndReadOnlyZipInspection'
        'engine.LocalNativeResumeLayoutInstrumentedTest#androidStartupPreservesMappedResumeAndBothPayloadNames'
        'InstalledLocalFileReattachTest#confirmedReattachmentVerifiesInPlaceAndSurvivesAColdEngineReopen'
        'InstalledLocalFileRenameTest#confirmedRenameKeepsTheFileVerifiesItAndSurvivesAColdEngineReopen'
        'InstalledLocalPayloadRelocationTest#copiedTransferVerifiesFromItsNewPlaceThenOnlyItsOriginalsAreRemoved'
        'InstalledArchiveSourceCleanupTest#verifiedExtractionAllowsDeletingOnlyItsExactVolumesAndTheyStaySkipped'
        'InstalledArchiveSourceCleanupTest#oneVolumeOfAHybridTransferIsCheckedAndDeletedUnderItsFullIdentity'
        'InstalledArchiveSourceCleanupTest#anInterruptedDeletionIsCheckedAgainAndFinishedAfterReopening'
        'InstalledArchiveSourceCleanupTest#aHybridTransferInSharedDownloadsDeletesOnlyItsOwnExtractedVolumes'
        'InstalledNestedZipTest#filesInsideInnerZipsAreSavedAutomatedAndCountTowardsCleanup'
        'InstalledNestedZipTest#filesInsideRarAndSevenZipSetsInAZipAreSavedAndCountTowardsCleanup'
        'InstalledNestedZipTest#archivesInsideATransfersOwnArchiveOpenAndShareItsReceipts'
        'storage.OwnedDownloadsMediaTypesInstrumentedTest#everyExtractableTypeIsPublishedAndReadBackWithTheMimeMediaStoreKeeps'
        'InstalledWatchedFolderPickerInstrumentedTest#selectPersistsReadOnlyAndTheExactFileOpensOrdinaryAddReview'
        'InstalledWatchedFolderPickerInstrumentedTest#androidRunsOnlyTheOptedInReadOnlyFolderCheckAndStopsAfterRevocation'
    )
fi
if [[ "$scope" == e1-registration || "$scope" == local-observations-and-e1 || "$scope" == local-observations-e1-and-archives ]]; then
    cases+=(
        'engine.LocalPeerDefinitionInstrumentedTest#livePeerReviewRetiresOnCancelAndRouteHold'
        'engine.LocalPeerDefinitionInstrumentedTest#isolatedPeerMetadataHasNoAddAuthorityUntilFullReview'
        'engine.LocalPeerDefinitionInstrumentedTest#anOrdinaryMagnetIsReviewedWithoutAnAdd'
        'engine.LocalPeerDefinitionInstrumentedTest#multipleCopiesProvePeerLayersBeforeStoppedAddAndColdReadback'
        'engine.LocalVerifiedRegistrationInstrumentedTest#pureV2AndHybridPersistTogetherThenRestoreAndRecheckStopped'
        'engine.LocalVerifiedRegistrationInstrumentedTest#checkedEnginePublishesOnlyDurableStoppedV2AndHybridRegistrations'
        'InstalledLocalTransferIdTest#canonicalDetailsLabelsPureV2LocatorAndCopiesItsSeparateFullDigest'
        'engine.LocalVerifiedRegistrationInstrumentedTest#unconfirmedEngineAddStaysPrivateAndHoldsThePlaceUntilRestart'
        'engine.LocalVerifiedRegistrationInstrumentedTest#changedCommittedDefinitionFailsReadbackAndStaysUnpublished'
        'engine.LocalVerifiedRegistrationInstrumentedTest#typedStatusNeedsTheRetainedOriginalDefinition'
        'engine.LocalVerifiedRegistrationInstrumentedTest#reviewedV2AndHybridFetchVerifiedBytesFromAnExactLoopbackPeer'
        'engine.LocalVerifiedRegistrationInstrumentedTest#hybridMagnetMetadataGainsTheVerifiedFullIdentityWithoutARestart'
        'engine.LocalVerifiedRegistrationInstrumentedTest#livePausedV2AndHybridCanBeCommittedWithoutClaimingExistingBytes'
        'engine.LocalVerifiedRegistrationInstrumentedTest#stoppedHybridBindsMultipleCopiesAcrossColdOpen'
        'engine.LocalVerifiedRegistrationInstrumentedTest#interruptedPendingDefinitionRetainsOriginalRequestUntilCommitted'
        'engine.LocalVerifiedRegistrationInstrumentedTest#refusesUnverifiedOrClaimedSnapshotsAndRequiresAnExplicitNewGeneration'
        'engine.LocalVerifiedRegistrationInstrumentedTest#definitionInsertFailureRollsBackTheResumeAndStaleWritersCannotReplaceIt'
        'engine.LocalVerifiedRegistrationInstrumentedTest#oversizedVerifiedSnapshotIsSavedWithoutLeafHashesAndRestoresBoundWithoutRecheck'
        'engine.LibtorrentAlertLoopShutdownInstrumentedTest#repeatedStopWithActiveAlertsLeaksNoUncaughtExceptionAndTheGuardIsInstalled'
        'engine.LocalVerifiedRegistrationInstrumentedTest#publicHybridAddThroughTheSharedExecutorIsVerifiedDurableAndExact'
    )
fi
protocol_args=()
b64() { printf '%s' "$1" | base64 -w 0; }
declare -A local_observation_cases=()
if [[ "$scope" == local-observations || "$scope" == local-observations-and-e1 || "$scope" == local-observations-e1-and-archives ]]; then
    observation_cases=(
        'engine.LocalPeerClassInstrumentedTest#peerClassesReadBackAcrossRestartsIndependentlyOfBans'
        'InstalledLocalSpeedCalendarTest#nativeLimitsFollowTheReviewedWindowAndReturnToNormalAtItsBoundary'
        'InstalledLocalActivityWindowTest#canonicalDetailsReportsTheNextBoundaryAfterTheExactJobPauses'
        'InstalledNativeControlsTest#reviewsTrackerPolicyAndVerifiesAnonymousUploadOnlyAndSuperSeeding'
        'InstalledDeviceStorageReadingTest#localOptionsCopiesTheDeviceAndFolderReadingsWithinTheirVisibleScope'
        'InstalledLocalPayloadTrafficTest#payloadCountersMatchBothNativePeersAndCopyOnlyExactObservedValues'
        'InstalledLocalSpeedHistoryTest#savedSpeedSamplesStayExactAndKeepAVisibleGapAcrossRecreation'
        'InstalledForeignPartialScanCopyTest#copiesRealScanResultsBeforeAddAndFromTheStoppedNativeJob'
        'InstalledPrivateTaskCheckpointCopyTest#copiesOnlyTheExactReviewedSavedCheckpoint'
        'LocalRenamedFileReviewInstrumentedTest#sharedPieceUsesTheExplicitSiblingDocumentAndRejectsItsWrongBytes'
        'InstalledLocalMeteredBaselineTest#foregroundBudgetKeepsAlreadyObservedUnmeteredBytesOutOfLaterMeteredUsage'
    )
    for observation_case in "${observation_cases[@]}"; do
        local_observation_cases["$observation_case"]=1
    done
    if [[ "$scope" == local-observations ]]; then
        cases=("${observation_cases[@]}")
    else
        cases+=("${observation_cases[@]}")
    fi
fi
if [[ "$scope" == browser-sharing ]]; then
    cases=('LocalBrowserSharingInstrumentedTest#runningPublicTransferReachesAWebRtcPeerThroughWssSignaling')
fi
if [[ "$scope" == local-layout ]]; then
    cases=('InstalledLocalFileReattachTest#confirmedReattachmentVerifiesInPlaceAndSurvivesAColdEngineReopen'
           'InstalledLocalFileRenameTest#confirmedRenameKeepsTheFileVerifiesItAndSurvivesAColdEngineReopen'
           'InstalledLocalFileRenameTest#renameSmallestFileAfterPagingAndPathSearchRetainsAllLargerSiblings'
           'InstalledLocalFileRenameTest#aVideoItsSubtitleAndTheirFolderAreRenamedInPrivateStorageAndReturned'
           'InstalledLocalFileRenameTest#aVideoItsSubtitleAndTheirFolderAreRenamedInAppDownloadsAndReturned'
           'InstalledLocalFileReattachTest#pureV2ReattachmentRequiresMerkleProofAndColdReadback'
           'InstalledLocalFileReattachTest#hybridReattachmentRequiresBothHashesAndColdReadback'
           'InstalledLocalFileReattachTest#v1SharedBoundaryReattachesBothEqualLengthFilesInReversePickerOrder'
           'InstalledLocalFileReattachTest#renamedFolderVerifiesSharedV1PiecesAndRestoresAllTwelveFilesCold'
           'InstalledLocalFileReattachTest#renamedFolderChecksEveryPureV2FileAndRefusesAChangedLastMember'
           'InstalledLocalFileReattachTest#renamedFolderVerifiesBothHybridDigestFamiliesBeforeOneCommit'
           'InstalledLocalFileReattachTest#hybridBatchRefusesOneChangedGrantAndCommitsBothMappingsTogether'
           'engine.LocalVerifiedDeletionInstrumentedTest#onlyTheReviewedSingleFileIsRemovedAfterFullNativeAndDiskChecks'
           'engine.LocalVerifiedDeletionInstrumentedTest#verifyEveryMemberAgainBeforeDeletingAnEntirePureV2Set'
           'engine.LocalVerifiedDeletionInstrumentedTest#virtualPadsAndPartFilesNeverInheritPayloadDeletionConsent'
           'StoppedMemberInstrumentedTest#v1'
           'StoppedMemberInstrumentedTest#pureV2'
           'StoppedMemberInstrumentedTest#hybrid'
           'StoppedMemberInstrumentedTest#activeHybridSeed'
           'engine.LocalFullCapacityInstrumentedTest#reviewedRemovalRetainsBothV2AndHybridFilesBeforeStartingTheTarget'
           'engine.LocalFullCapacityInstrumentedTest#onlyTheConsentedHybridPayloadIsDeletedBeforeStartingTheTarget'
           'engine.LocalFolderIdentityInstrumentedTest#interruptedShareExitKeepsExactChoicesAcrossColdHybridRestarts'
           'engine.LocalFolderIdentityInstrumentedTest#stoppedPureV2FindMoveAndColdRecovery'
           'engine.LocalFolderIdentityInstrumentedTest#stoppedHybridFindMoveAndColdRecovery'
           'engine.LocalFolderIdentityInstrumentedTest#pureV2RestoresTheOriginalNameThenVerifiesItCold'
           'engine.LocalFolderIdentityInstrumentedTest#hybridRestoresTheOriginalNameThenVerifiesItCold')
fi
if [[ "$scope" == cross-seed-copy ]]; then
    cases=('LocalDetailsOperationsInstrumentedTest#independentCandidateCopyChecksBothEndsBeforeSeparateStoppedAddAndColdReadback'
           'LocalDetailsOperationsInstrumentedTest#renamedReorderedCandidateCopyUsesItsOwnNamesBeforeSeparateStoppedAdd'
           'LocalDetailsOperationsInstrumentedTest#hybridCopyChecksReorderedRootsAndBothPieceSignatures'
           'LocalDetailsOperationsInstrumentedTest#hybridToReorderedV1UsesEntireEqualLengthMemberSignatures'
           'LocalDetailsOperationsInstrumentedTest#hybridToReorderedV1PreservesExplicitPaddingWithoutCopyingIt'
           'LocalDetailsOperationsInstrumentedTest#mappedPureV2MemberCopiesOnlyItsConfirmedBacking'
           'LocalDetailsOperationsInstrumentedTest#mappedHybridMemberCopiesOnlyItsConfirmedBacking'
           'LocalDetailsOperationsInstrumentedTest#joinedAndSplitCandidatesCopyOnlyAfterEveryPieceMatches')
fi
if [[ "$scope" == plex-batch ]]; then
    cases=('LocalSingleLibraryMediaStoreCopyInstrumentedTest#reviewedPlexBatchPreservesSeedingAndPairsSubtitle'
           'LocalSingleLibraryMediaStoreCopyInstrumentedTest#cancelledFlatBatchKeepsFirstVerifiedCopyAndReportsUnpublishedRemainder')
fi
if [[ "$scope" == secret-input ]]; then
    cases=('SecurePasswordInputInstrumentedTest#passwordDefaultsHiddenAndEyeTogglesWithoutChangingCredentials'
           'SecurePasswordInputInstrumentedTest#enlargedTextKeepsPasswordToggleOperableAndRespectsDisable'
           'SecurePasswordInputInstrumentedTest#serviceKeyKeepsCursorAndHidesAgainAfterPause'
           'InstalledClientProxyTest#aServerWithAProxyIsReachedOnlyThroughItOnAndroid'
           'InstalledClientProxyTest#aProxySignInReachesOnlyThatProxyOnAndroid'
           'InstalledClientProxyTest#aPrivateAuthorityIsReadFromAnAnnotatedFileOnAndroid')
fi
if [[ "$scope" == local-intake ]]; then
    cases=('InstalledLocalIntakeTest#onlyNewAuthorizedTrackerlessMagnetsReachTheLocalEngineOnce')
fi
if [[ "$scope" == sftp-delivery ]]; then
    cases=('InstalledSftpDeliveryTest#recoverAnInterruptedCopyWithoutRewritingThePartial'
           'InstalledSftpDeliveryTest#interruptAfterTheLocalCreateReceipt'
           'InstalledSftpDeliveryTest#resumeFromTheLocalJournalAndVerifiedHybridSource'
           'InstalledWebDavDeliveryTest#lostWriteResponseHoldsTheCopyUntilAReviewedReadbackAfterReopening'
           'InstalledSftpDeliveryTest#recoverTwoPendingFolderMembersWithoutReplayingEitherUpload'
           'InstalledSftpDeliveryTest#aLargeFileIsContinuedCopiedOnAndRetrieved'
           'InstalledSftpDeliveryTest#aFinishedFolderIsDeliveredAfterARestartWithItsKeptPassword')
    python3 -m pip install 'WsgiDAV==4.3.3' 'cheroot==10.0.1'
    bash tools/interop/installed_sftp.sh start "$scratch"
    trap 'if [[ -n "${dav_pid:-}" ]]; then kill "$dav_pid" || true; fi; docker stop --time 2 "$(cat "$scratch/container")" >/dev/null || true; docker volume rm "$(cat "$scratch/quota-volume")" >/dev/null || true; rm -rf -- "$scratch"' EXIT
    python3 -c 'import secrets; print(secrets.token_hex(24))' > "$scratch/dav-key"
    CHUNKS_WEBDAV_LOCAL_ROOT="$scratch/dav" CHUNKS_WEBDAV_KEY="$(cat "$scratch/dav-key")" \
        CHUNKS_WEBDAV_WITNESS="$scratch/dav-requests" python3 tools/interop/start_webdav_fixture.py > "$scratch/dav-log" 2>&1 &
    dav_pid=$!
    curl --silent --show-error --retry 8 --retry-connrefused --retry-delay 1 \
        --output /dev/null http://127.0.0.1:20896/collection/
    kill -0 "$dav_pid"
    timeout 20s adb reverse tcp:20896 tcp:20896
    timeout 15s adb shell -T "run-as $pkg sh -c 'umask 077; cat > dav-fixture'" < "$scratch/dav-key"
    timeout 20s adb reverse tcp:42224 tcp:42224
    timeout 15s adb shell -T "run-as $pkg sh -c 'umask 077; cat > sftp-fixture'" < "$scratch/login"
fi
if [[ "$scope" == ssl-torrent ]]; then
    cases=('LocalSslTorrentInstrumentedTest#keystoreSealedCertificateReceivesFromACertifiedSeedAndABarePeerDoesNot')
fi
if [[ "$scope" == metered-budget ]]; then
    protocol_args=(-e chunksMeteredBaseline authorized)
    cases=('InstalledLocalMeteredBaselineTest#foregroundBudgetKeepsAlreadyObservedUnmeteredBytesOutOfLaterMeteredUsage')
fi
if [[ "$scope" == reviewed-deluge-queue ]]; then
    timeout 20s adb reverse tcp:19102 tcp:18112 >/dev/null
    protocol_args=(
        -e chunksDelugeAdmission authorized
        -e chunksDelugeTarget "${CHUNKS_DELUGE_PIECE_HASH:?}"
        -e chunksDelugeAdmissionTokenB64 "${CHUNKS_DELUGE_PIECE_TOKEN_B64:?}"
    )
    cases=('ProtocolClientInstalledJourneyTest#delugeAdmissionConfirmsWaitingAndMixedActions')
fi
if [[ "$scope" == reviewed-qbit-queue ]]; then
    timeout 20s adb reverse tcp:19091 tcp:19091 >/dev/null
    protocol_args=(
        -e chunks_protocol_queue authorized
        -e chunks_protocol_kind_b64 "$(b64 QBITTORRENT)"
        -e chunks_protocol_url_b64 "$(b64 http://127.0.0.1:19091/)"
        -e chunks_protocol_user_b64 "$(b64 admin)"
        -e chunks_protocol_pass_b64 "$(b64 "${CHUNKS_TEST_QUEUE_PASSWORD:?}")"
    )
    cases=('ProtocolClientInstalledJourneyTest#installedQueueReviewMovesOnlyAfterConfirmationAndVerifiesTheStoppedRoster')
fi
if [[ "$scope" == remote-piece-maps ]]; then
    timeout 20s adb reverse tcp:19091 tcp:19091 >/dev/null
    timeout 20s adb reverse tcp:19092 tcp:19092 >/dev/null
    protocol_args=(
        -e chunks_protocol_piece_map "${CHUNKS_TEST_PIECE_HASH:?}"
        -e chunks_protocol_url_b64 "$(b64 http://127.0.0.1:19091/)"
        -e chunks_protocol_user_b64 "$(b64 admin)"
        -e chunks_protocol_pass_b64 "$(b64 "${CHUNKS_TEST_QUEUE_PASSWORD:?}")"
    )
    cases=(
        'ProtocolClientInstalledJourneyTest#qbittorrentDetailsReadsTheExactMissingPieceAndCopiesTheVisibleReport'
        'ProtocolClientInstalledJourneyTest#transmissionDetailsCorroboratesTheExactShortTailAndMissingPiece'
        'ProtocolClientInstalledJourneyTest#delugeDetailsReviewsAndCopiesTheExactStoppedPieceReport'
    )
fi
record_platform_failure() {
    # Platform and Compose setup failures may occur before any Chunks test
    # frame. Retain only exception class and fixed-shape code locations.
    python3 - "$scratch/instrumentation.txt" <<'PY'
import re
import sys
from pathlib import Path

prefix = r"(?:androidx?|java|kotlinx?|(?:org\.)?junit|io\.github\.gamesbyian\.chunks)"
name = prefix + r"(?:\.[A-Za-z_$][A-Za-z0-9_$]{0,99}){1,16}"
exception = re.compile(r"^(?:INSTRUMENTATION_STATUS: stack=|Caused by: )(" + name + r")(?:[:\s]|$)")
frame = re.compile(r"\s*at (" + name + r"\([A-Za-z0-9_$]{1,100}\.(?:java|kt):[0-9]{1,6}\))\s*")
exceptions, locations = [], []
for line in Path(sys.argv[1]).read_text(encoding="utf-8", errors="replace").splitlines():
    if match := exception.match(line):
        exceptions.append(match[1])
    if match := frame.fullmatch(line):
        locations.append(match[1])
for value in list(dict.fromkeys(exceptions))[:8] + list(dict.fromkeys(locations))[:16]:
    print("CHUNKS_RUNTIME_FAILURE", value)
PY
}

record_aligned_create_focus() {
    # Retain only the test's fixed vocabulary and only after this case's own marker.
    timeout 12s adb logcat -d -v brief -s ChunksFocusWitness:I '*:S' |
        awk '
            /CHUNKS_ALIGNED_CREATE_BEGIN$/ { marked = 1; witness = ""; next }
            marked && match($0, /CHUNKS_SAFE_DIAG aligned-create-picker stage=(before-aligned-folder-launch|after-aligned-folder-grant|before-aligned-hash-copy|after-aligned-clipboard-sentinel) surface=(documents-ui|launcher|system-ui|framework|permission-controller|chunks|unavailable|other) launcherAnr=(true|false) waitClicked=(true|false)$/) {
                witness = substr($0, RSTART, RLENGTH)
            }
            marked && match($0, /CHUNKS_SAFE_DIAG aligned-create-root stage=(provider-row|folder-row|use-folder|confirm-grant) providerRow=(present|absent|unavailable) drawerOpen=(true|false) folderVisible=(true|false) childVisible=(true|false) drawerOpens=[0-2] surface=(documents-ui|launcher|system-ui|framework|permission-controller|chunks|unavailable|other) showRootsVisible=(true|false) launcherAnr=(true|false) waitClicked=(true|false)$/) {
                witness = substr($0, RSTART, RLENGTH)
            }
            END { if (witness != "") print witness }
        '
}

failed=0
for name in "${cases[@]}"; do
    # The real picker has its own system task. Give each picker method the
    # same cold application precondition used by the ordinary native shards.
    if [[ "$name" == InstalledWatchedFolderPickerInstrumentedTest\#* ]]; then
        timeout 15s adb shell pm clear --user 0 "$pkg" | grep -Fx Success
    fi
    if [[ "$name" == 'InstalledSftpDeliveryTest#resumeFromTheLocalJournalAndVerifiedHybridSource' ]]; then
        bash tools/interop/installed_sftp.sh release-quota "$scratch"
        # Fault injection, outside the counted JUnit cases. Require an actual process death.
        timeout 90s adb shell am instrument --user 0 -w -r -e chunksKillAtCreate authorized \
            -e class "$pkg.InstalledSftpDeliveryTest#dieWithExclusiveHandleBeforeAcknowledgingCreate" \
            "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$scratch/create-death.txt" 2>&1
        grep -Fq "Process crashed" "$scratch/create-death.txt"
        echo "SFTP process died during exclusive create, checking the journal after restart"
        # Keep the app-private journal and re-authorize with a new engine after restart.
        timeout 15s adb shell am force-stop --user 0 "$pkg"
    fi
    case_timeout=4m
    case_args=()
    if [[ -n "${local_observation_cases[$name]:-}" ]]; then
        timeout 15s adb shell pm clear --user 0 "$pkg" | tr -d '\r' | grep -Fx Success
        case_timeout=6m
        case_args=(-e chunksLocalObservations authorized)
    fi
    large_text=false
    case "$name" in
        InstalledLocalMeteredBaselineTest\#*)
            if [[ -n "${local_observation_cases[$name]:-}" ]]; then case_args+=(-e chunksMeteredBaseline authorized); fi
            ;;
        InstalledLocalSpeedHistoryTest\#*|InstalledTransferDisplayPortabilityTest\#*) large_text=true ;;
        InstalledPinnedTransferViewsTest\#*)
            large_text=true
            case_args=(-e chunksPinnedViews authorized)
            ;;
    esac
    if [[ "$large_text" == true ]]; then
        display_font_scale="$(timeout 15s adb shell settings get system font_scale | tr -d '\r\n')"
        timeout 15s adb shell settings put system font_scale 2.0
        [[ "$(timeout 15s adb shell settings get system font_scale | tr -d '\r\n')" == 2.0 ]]
        printf 'display_font_scale=2.0\n' >> "$out/installed-identity.txt"
    fi
    case_name="$pkg.$name"
    method="${name#*#}"
    if [[ "$method" == transmissionDetailsCorroboratesTheExactShortTailAndMissingPiece ]]; then
        timeout 15s adb shell pm clear --user 0 "$pkg" | tr -d '\r' | grep -Fx Success
        protocol_args=(
            -e chunks_protocol_transmission_pieces "${CHUNKS_TEST_TRANSMISSION_HASH:?}"
            -e chunks_protocol_url_b64 "$(b64 http://127.0.0.1:19092/transmission/rpc)"
            -e chunks_protocol_user_b64 "$(b64 chunks-fixture)"
            -e chunks_protocol_pass_b64 "$(b64 "${CHUNKS_TEST_TRANSMISSION_PASSWORD:?}")"
        )
    fi
    if [[ "$method" == delugeDetailsReviewsAndCopiesTheExactStoppedPieceReport ]]; then
        timeout 15s adb shell pm clear --user 0 "$pkg" | tr -d '\r' | grep -Fx Success
        timeout 20s adb reverse tcp:19102 tcp:18112 >/dev/null
        protocol_args=(
            -e chunksDelugePieceReport authorized
            -e chunksDelugePieceHash "${CHUNKS_DELUGE_PIECE_HASH:?}"
            -e chunksDelugePieceTokenB64 "${CHUNKS_DELUGE_PIECE_TOKEN_B64:?}"
        )
    fi
    printf 'CHUNKS_RUNTIME_CASE: %s\n' "$case_name"
    aligned_create_marked=0
    if [[ "$name" == InstalledCreateShareHandoffInstrumentedTest\#* ]] &&
            timeout 10s adb shell log -t ChunksFocusWitness CHUNKS_ALIGNED_CREATE_BEGIN; then
        aligned_create_marked=1
    fi
    status=0
    timeout --signal=TERM --kill-after=15s "$case_timeout" adb shell am instrument --user 0 -w -r \
        -e class "$case_name" "${protocol_args[@]}" "${case_args[@]}" "$pkg.test/androidx.test.runner.AndroidJUnitRunner" \
        > "$scratch/instrumentation.txt" 2>&1 || status=$?
    if [[ "$large_text" == true ]]; then
        if [[ "$display_font_scale" == null ]]; then
            timeout 15s adb shell settings delete system font_scale >/dev/null
        else
            timeout 15s adb shell settings put system font_scale "$display_font_scale"
        fi
    fi
    receipt=0
    python3 tools/parse_instrumentation_stream.py --raw "$scratch/instrumentation.txt" \
        --junit "$out/TEST-$method.xml" --require-case "$case_name" || receipt=$?
    printf 'case=%s adb=%s receipt=%s\n' "$case_name" "$status" "$receipt" >> "$out/cases.txt"
    if [[ "$scope" == remote-piece-maps ]]; then
        timeout 5s adb logcat -d -s 'ChunksPieceWitness:I' '*:S' 2>/dev/null |
            grep -Eo 'CHUNKS_SAFE_DIAG remote-piece-focus focused=(true|false) foregroundIsChunks=(true|false) waitClicked=(true|false)$' |
            tail -n 1 || true
        if [[ "$name" == ProtocolClientInstalledJourneyTest\#qbittorrentDetailsReadsTheExactMissingPieceAndCopiesTheVisibleReport ]]; then
            timeout 5s adb logcat -d -v raw -s 'ChunksPieceWitness:I' '*:S' 2>/dev/null |
                grep -Ex 'CHUNKS_SAFE_DIAG (typed-connect stage=[a-z-]+ prior=[a-z-]+ save=[a-z-]+|qbit-connect ui=[a-z-]+ independent=[a-z-]+)' |
                tail -n 2 || true
        fi
    fi
    if (( status != 0 || receipt != 0 )); then
        failed=1
        record_platform_failure | tee "$out/$method-failure.txt"
        if [[ "$scope" == reviewed-qbit-queue ]]; then
            timeout 10s adb logcat -d -v raw -s ChunksQueueWitness:I '*:S' |
                grep -Ex 'CHUNKS_SAFE_DIAG (qbit-admission bystandersStopped=([0-2]|unavailable) target=[A-Z_]+ receipt=(confirmed|cancelled|stop-unconfirmed|receipt-blocked|target-files-unverified|roster-changed|review-retired|refused|pending|uncertain|interrupted|approval-visible|unobserved) read=(DNS|REFUSED|TIMEOUT|NO_ROUTE|TLS_CERTIFICATE|TLS_CHANGED|TLS|CONNECTION_LOST|UNKNOWN|NONE)|qbit-step stage=(before-approval|after-approval|before-stop-[0-9]+|stop-dispatch-[0-9]+|stop-outcome-[0-9]+-(changed|unreadable|selection|refused|verified|pending|uncertain)|after-stop-commit-[0-9]+|before-target|after-target)|qbit-cancel job=(true|false) current=(true|false) owner=(true|false) privacy=(true|false) login=(true|false) timeout=(true|false))' |
                tail -n 16 | tee -a "$out/$method-failure.txt" || true
        fi
        if (( aligned_create_marked )); then
            record_aligned_create_focus | tee -a "$out/$method-failure.txt" || true
        fi
        if [[ "$name" == InstalledLocalSpeedCalendarTest\#* ]]; then
            timeout 10s adb logcat -d -v raw -s ChunksCalendarWitness:I '*:S' |
                grep -Ex 'CHUNKS_SAFE_DIAG speed-calendar sameCalendar=(true|false) hasOverride=(true|false) activeWindow=(true|false) nativeNormal=(true|false)' |
                tail -n 1 | tee -a "$out/$method-failure.txt" || true
        fi
        if [[ "$name" == InstalledLocalPayloadTrafficTest\#* ]]; then
            timeout 10s adb logcat -d -v raw -s ChunksPayloadWitness:I '*:S' |
                grep -Ex 'CHUNKS_SAFE_DIAG payload-copy hasClip=(true|false) sentinel=(true|false) downloadMatches=(true|false) uploadMatches=(true|false)' |
                tail -n 1 | tee -a "$out/$method-failure.txt" || true
        fi
    fi
    # A timed-out invocation might still be running in Android. Do not reuse it.
    if (( status == 124 || status == 137 )); then
        exit 1
    fi
done
if [[ "$scope" == sftp-delivery && "$failed" == 0 ]]; then
    bash tools/interop/installed_sftp.sh verify "$scratch" | tee "$out/destination.txt"
fi
if [[ "$scope" == remote-piece-maps ]]; then
    timeout 15s adb shell pm clear --user 0 "$pkg" | tr -d '\r' | grep -Fx Success
    mkdir -p "$out/rtorrent"
    python3 experiments/remote-client-expansion/rtorrent_piece_witness.py \
        bash tools/installed_rtorrent_piece_case.sh "$out/rtorrent" "$scratch" || failed=1
fi
if [[ "$scope" == remote ]] && (( failed == 0 )); then
    # The paired job already verified both installed APKs and the guest API.
    # The established runner reuses those APKs and independently checks each
    # exact remote outcome, including interruption and refused replay.
    for lane in transmission-rtorrent qbittorrent-deluge; do
        lane_status=0
        bash tools/installed_protocol_client.sh "$lane" || lane_status=$?
        evidence="$RUNNER_TEMP/interop/evidence"
        printf 'CHUNKS_RUNTIME_PROTOCOL: api=%s lane=%s status=%s\n' "$api" "$lane" "$lane_status"
        if [[ -d "$evidence" ]]; then
            mv -- "$evidence" "$out/protocol-$lane"
        fi
        if (( lane_status != 0 )); then
            exit "$lane_status"
        fi
        [[ "$(cat "$out/protocol-$lane/passed-lane")" == "$lane" ]]
        [[ "$(cat "$out/protocol-$lane/source-sha")" == "$source_sha" ]]
        [[ "$(cat "$out/protocol-$lane/source-tree")" == "$source_tree" ]]
    done
fi
if [[ "$scope" == resume-death ]] && (( failed == 0 )); then
    # The deliberate kill requires a clean disposable Local registration.
    timeout 15s adb shell pm clear --user 0 "$pkg" | tr -d '\r' | grep -Fx Success
    resume_status=0
    bash tools/installed_partial_resume_death.sh "$api" || resume_status=$?
    evidence="$RUNNER_TEMP/chunks-resume-death-api$api"
    if [[ -d "$evidence" ]]; then
        mv -- "$evidence" "$out/resume-death"
    fi
    printf 'CHUNKS_RUNTIME_RESUME_DEATH: api=%s status=%s\n' "$api" "$resume_status"
    exit "$resume_status"
fi
if [[ "$scope" == archive-family || "$scope" == archive-and-saved-views || "$scope" == local-observations-e1-and-archives ]] && (( failed == 0 )); then
    bash tools/batch_cold_restore_probe.sh "$api" nested | tee "$out/archive-nested-cold-restore.txt"
fi
exit "$failed"
