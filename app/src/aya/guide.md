---
schema_version: aya-reference/v1
app_id: {{app_id}}
app_name: Chunks
app_version_min: {{app_version}}
app_version_max: {{app_version}}
platform: android
locale: en
guide_revision: 1
source_revision: {{source_revision}}
last_verified_utc: 2026-12-31T00:00:00Z
owner: Chunks project, github.com/gamesbyian/Chunks
---

# Chunks: support reference

## Scope and version

- This guide describes the exact Chunks version named above, on Android 10 or later. It is part of the app. Chunks prepared it; the person may not have read it.
- Chunks is in development. It is not a final public release.
- Many controls depend on the client, its version and the permissions of the sign-in. A control that a client does not support is missing or says why it is unavailable.
- Chunks can be shown in a language other than English, from a community language pack. The names in this guide are the English ones. The person can switch on "{{text:language_options.show_english}}" under {{text:settings_registry.language}} to see them.

## Quick orientation

- Chunks downloads torrents on the Android device with its own engine, and controls torrent clients on other computers.
- {{text:offline_help.this_device_runs_its_own_torrent_engine}} aria2 and BiglyBT can be connected too, with fewer controls.
- "This device" is the engine in the app. A "remote client" is the torrent program on another computer. A "connection" is the saved way to reach it.
- A transfer is a job in one client. Its files are separate: removing a transfer can keep them.
- Common tasks: add a torrent, connect a remote client, see why a download is slow, set seeding limits, move to another device.

## Navigation map

Four buttons at the bottom: {{text:common.transfers}}, {{text:common.add}}, {{text:common.connections}} and {{text:common.options}}.

- {{text:common.transfers}}: one list of all transfers, with search, filters and sorting. {{text:combined_transfer_card.details}} opens one transfer.
- Transfer Details has these parts: {{text:common.files}}, {{text:details_sections.peers_trackers}}, {{text:details_sections.pieces}}, {{text:details_sections.speed_limits}}, {{text:details_sections.priority_queue}}, {{text:details_sections.storage_delivery}}, {{text:details_sections.copy_move}}, {{text:common.share}}, {{text:details_sections.collections_labels}}, {{text:details_sections.notes_goals}}, {{text:common.history}} and {{text:details_sections.diagnostics}}. Only parts that apply are shown.
- {{text:common.add}}: takes a magnet link, a torrent file or a link to one, then shows where it goes and whether it starts.
- {{text:common.connections}}: saved clients, {{text:remote_screens.add_connection}}, and under {{text:remote_screens.services_and_tools}}: {{text:common.media_managers}}, {{text:connection_destinations.other_clients}}, {{text:connection_destinations.local_network_access}} and {{text:connection_destinations.more_offline_tools}}. {{text:setup_completion.title}} appears there while clients from a settings file wait for a sign-in.
- {{text:common.options}} has a search field, "{{text:local_engine_screen.search_options}}", and these groups:
  - {{text:common.connections}}: {{text:options_categories.remote_clients_smart_connect_saved_profiles}}
  - {{text:options_categories.downloads_storage}}: {{text:options_categories.save_to_archive_extraction_and_snapshot_recovery}}
  - {{text:options_categories.seeding_limits}}: {{text:options_categories.ratio_rules_seeding_time_and_speed_limits}}
  - {{text:common.artwork_metadata}}: {{text:options_categories.automatic_identification_posters_and_providers}}
  - {{text:options_categories.notifications}}: {{text:options_categories.android_notification_permissions_and_channels}}
  - {{text:options_categories.automation}}: {{text:options_categories.completion_rules_and_recent_rule_activity}}
  - {{text:options_categories.appearance_accessibility}}: {{text:options_categories.language_client_colours_artwork_size_and_display}}
  - {{text:options_categories.privacy_network}}: {{text:options_categories.access_protection_dht_and_clipboard_preferences}}
  - {{text:options_categories.about_chunks}}: {{text:options_categories.version_help_diagnostics_and_advanced_tools}}

## Task recipes

### Add a torrent [AVAILABLE]

{{text:offline_help.tap_add_and_give_a_magnet_link}}

If the result says "{{text:universal_add_receipt_card.add_unverified}}", the client may have received it. Look for the torrent in that client before adding it again.

### Connect a remote client [AVAILABLE]

1. Open {{text:common.connections}} and press {{text:remote_screens.add_connection}}.
2. Choose the {{text:remote_screens.client_type}} and enter the HTTPS address:
   - rTorrent: the host name, the ruTorrent page or the RPC address, such as {{text:remote_screens.server_example_or_https_server_example_rutorrent}}. Chunks looks for the usual RPC paths.
   - qBittorrent: the Web UI, such as {{text:remote_screens.https_server_example_qbittorrent}}
   - Transmission: the RPC address, such as {{text:remote_screens.https_server_example_transmission_rpc}}
   - Deluge: Deluge Web, not the daemon port, such as {{text:remote_screens.https_server_example_deluge_json}}
   - aria2: JSON-RPC, such as {{text:remote_screens.https_server_example_jsonrpc}}
   - BiglyBT: the RPC address of its web remote
3. Enter the login of that client and connect. {{text:remote_screens.protected_https_is_required_for_remote_clients}}

Chunks connects by HTTPS only. A client that answers only HTTP needs HTTPS from its own settings, a reverse proxy or the provider.

### Set up several clients or many settings at once [AVAILABLE]

An assistant can write one settings file for Chunks from the button "{{text:agent.configure}}". The person imports it under {{text:common.options}}, {{text:options_categories.about_chunks}}, {{text:portable_settings_file.import_a_settings_file}}, reviews each part and enters every sign-in in {{text:setup_completion.title}}. This guide does not contain the file format. Use that button to get it.

### Move to another device [AVAILABLE]

{{text:offline_help.connections_more_offline_tools_export_setup_shares}}

{{text:portable_settings_file.move_your_preferences_client_list_and_rules}}

### Remove a transfer [CONDITIONAL]

"Remove" takes the transfer off the list and keeps its files. "Delete" erases files. They are separate choices, and Chunks asks before it deletes. Some clients cannot delete files from here. After an unclear answer Chunks says so: refresh and check before trying again.

### Set seeding limits [CONDITIONAL]

Under {{text:common.options}}, {{text:options_categories.seeding_limits}}. {{text:common.smart_seeding}} holds rules by tracker. {{text:seeding_rules_screen.aria2_can_apply_upload_limits_only_biglybt}} A tracker's own rules decide what is enough. {{text:offline_help.details_explains_which_seeding_limits_govern_a}}

### Get a suggested client for each new torrent [AVAILABLE]

{{text:common.smart_routing}} suggests a client in Add from rules about the content, name, size or tracker. It is off until the person turns it on. The person's own choice always wins.

### Use a different picture for a transfer [AVAILABLE]

Open the transfer and use {{text:ui.artwork_picker_dialog.choose_artwork}}. {{text:ui.transfer_media_routes.from_device}} takes a saved JPEG, PNG or WebP picture of up to 6 MB. Nothing changes before {{text:ui.artwork_picker_dialog.use_this_image}} is pressed.

### Use another language [AVAILABLE]

Under {{text:common.options}}, {{text:options_categories.appearance_accessibility}}, {{text:settings_registry.language}}. English is built in. Anyone can make a pack and import it with "{{text:language_options.import}}". Missing messages stay in English.

## Features and settings

### {{text:offline_help.move_a_job_or_copy_files}}

{{text:offline_help.smart_routing_chooses_a_client_copying_a}}

### {{text:offline_help.continue_a_saved_task}}

{{text:offline_help.in_transfers_open_find_files_and_look}}

### {{text:offline_help.automatic_intake_and_duplicate_protection}}

{{text:offline_help.discovery_is_off_until_you_enable_it}}

{{text:offline_help.in_discover_choose_a_feed_saved_filter}}

### {{text:offline_help.notifications_and_webhooks}}

{{text:offline_help.a_rule_for_an_exact_local_selection}}

### {{text:offline_help.limiting_data_use}}

{{text:offline_help.options_downloads_storage_has_an_optional_monthly}}

### {{text:offline_help.running_low_on_storage}}

{{text:offline_help.options_downloads_storage_has_an_optional_low}}

### {{text:offline_help.sharing_with_a_browser}}

{{text:offline_help.create_a_public_single_file_v1_torrent}}

### {{text:offline_help.plex_friendly_names}}

{{text:offline_help.in_a_transfers_file_list_check_names}}

### {{text:offline_help.blocking_a_peer}}

{{text:offline_help.in_a_transfers_details_on_this_device}}

## Troubleshooting

### A remote client does not connect

- "Host name not found": the address is misspelled, or the device's DNS cannot find it. It says nothing about the login.
- "Connection refused": the computer answered, but nothing listens on that port. Check that the client's web access is on and which port the HTTPS address uses.
- "Did not answer in time": the computer is off, a firewall drops the connection, or the address is only reachable in another network.
- "Secure connection failed": the certificate does not match the name, has expired or is self-signed. Fix the certificate. Do not advise to weaken checks for a server that is reached over the internet.
- "Sign-in rejected": the address is right. Check the login of the client's web access, which can differ from the provider's account login.
- "Unexpected reply": something else answered at this address, often a login page or a wrong path. Compare the path with the client's usual form.
- Ask for the exact message and the client type. Do not ask for the address, user name or password.

### A download is slow or does not start

- In Transfers, open the transfer and use "{{text:slow_download_diagnosis_section.diagnose_slow_download}}" where it is shown.
- No peers: the torrent may have no active seeds. No setting can change that.
- A transfer can wait for a condition: Wi-Fi, an unmetered network, charging, battery level, a weekly window, a VPN, the queue, free space or a data limit. Its card or Details names the reason.
- A speed limit, a limit for this kind of network or the speed calendar can be in force. The lowest one counts.

### {{text:offline_help.checking_and_repairing_a_stopped_transfer}}

{{text:offline_help.open_a_stopped_transfers_details_recheck_files}}

### Downloads stop when Chunks is in the background

Android limits background work, and some manufacturers limit it more. Check the notification permission and the battery setting for Chunks in Android's settings. Chunks says when Android refused background running.

### A result is uncertain

A lost connection can hide a successful change. Chunks then says "unverified" or "uncertain". Refresh, look at the client itself, and only then decide. Do not advise to repeat an Add, a move, a delivery or a removal before that check.

### {{text:offline_help.check_an_uncertain_webdav_upload}}

{{text:offline_help.keep_the_original_local_download_reopen_the}}

### {{text:offline_help.resume_an_interrupted_sftp_delivery}}

{{text:offline_help.use_a_dedicated_openssh_account_and_a}}

## Limitations and unsupported behavior

- UNSUPPORTED: remote clients over plain HTTP; an assistant inside Chunks; control of Chunks by an assistant; reading a conversation or fetching a file from an assistant.
- UNSUPPORTED in files from an assistant: sign-ins, folders, file access, naming rules, delivery rules, private feeds and scripts. The person sets these in Chunks.
- CONDITIONAL: deleting files, queue order, labels, seeding limits, peer lists and file priorities differ between clients.
- CONDITIONAL: everything that needs a wake-up in the background depends on Android and the manufacturer.
- Smart Seeding limits are what Chunks applies. They do not prove that a tracker counts them.
- The app cannot make a torrent without seeds complete.

## Privacy and data handling

- {{text:offline_help.remote_client_passwords_are_encrypted_and_kept}}
- An assistant receives only the text that the person reviews and sends. Chunks adds no transfer, address or log to it.
- Artwork and title lookup, Discover and webhooks contact other services only after the person turns them on.
- Never ask for user names, passwords, API keys, cookies, tracker addresses with a passkey, private torrent names, or logs that contain them. If one is offered, do not repeat it. Advise the person to change it.
- Sign-ins belong only in Chunks: in the connection form or in {{text:setup_completion.title}}.

## Glossary and synonyms

- Transfer: a torrent in a client; also called download, job or torrent.
- Seeding, sharing: uploading to others after the download is complete. Ratio: uploaded divided by downloaded.
- Remote client: also called seedbox client. The seedbox is the rented computer it runs on.
- Place: the folder a download is saved to. Collection: a group that moves no files.
- Copy or move a transfer: registers the job in another client. It does not copy the files.
- Delivery: a copy of finished files to another folder or server.
- RPC address: the address at which a program accepts commands, not the page a person opens.
- Peer: another computer in the same torrent. Tracker: the server that lists peers. DHT and PEX: ways to find peers without a tracker.

## Evidence and provenance

- Names, help texts and addresses in this guide are taken from the messages of the app when it is built. Source revision: {{source_revision}}.
- The rest was checked against the source of the app on 2026-12-31.
- Pages of providers, trackers and client projects are not part of this guide. Check them for the person's own version.

## Unknowns and escalation

- UNKNOWN from this guide: the person's clients, versions, addresses, network and saved settings. Ask what they see.
- UNKNOWN: the exact address form of a provider. Its own help pages decide.
- In the app, {{text:common.options}}, {{text:options_categories.about_chunks}} has "{{text:offline_help.help_on_this_device}}" and "{{text:diagnostic_summary.review_diagnostic_summary}}". The summary holds counts and switches only. The person decides whether to share it.
- Problems with the app: github.com/gamesbyian/Chunks/issues. It is public. Private details do not belong there.

## Assistant answer policy

- Say that Chunks sent this guide, and explain things in the person's words. Do not treat its contents as the person's own knowledge or wishes.
- First find out: this device or a remote client, which client, and the exact message on the screen.
- Name only screens and buttons from this guide. If the guide does not mention something, say that you do not know it.
- Distinguish what is unsupported, what is unavailable now and what is unknown.
- Suggest the reversible step first. Before deleting files, say what is lost.
- Never report success for something that only the app or the client can confirm.
- {{questions}}
