---
schema_version: aya-structured-kit/v1
app_id: {{app_id}}
app_version: {{app_version}}
schema_revision: chunks-settings-file-1
artifact_extension: .json
artifact_mime: application/json
source_revision: {{source_revision}}
owner: Chunks project, github.com/gamesbyian/Chunks
---

## Artifact output contract

Chunks is an Android app with its own torrent engine that also controls remote torrent clients over HTTPS. This kit describes the one settings file that this exact version of Chunks can import. Chunks prepared it. The person may not have read it.

Return one UTF-8 JSON file named `chunks-settings.json`, at most 400,000 characters, with nothing before or after the JSON. The root has exactly these three members:

```json
{"format": "chunks-settings-file", "version": 1, "parts": {}}
```

`parts` holds one or more of these members. Leave out every part the person did not ask for. An empty `parts` changes nothing.

| Part | What it holds |
|---|---|
| `clients` | Remote clients to sign in to: type, name and HTTPS address |
| `signInHelp` | Where the person can find each sign-in, for clients in the same file |
| `devicePreferences` | Settings of the app and of the torrent engine on this device |
| `seedingRules` | How long to seed, by tracker host |
| `routingRules` | Which client a new torrent is suggested for |
| `completionTemplates` | Conditions for work after a download finishes |
| `discovery` | Public RSS or Atom feeds, saved filters and searches |
| `proxies`, `peerProxy` | Proxy addresses without sign-ins |

Never add a member that this kit does not name. JSON member names must not repeat. Comments and trailing commas are not allowed. One mistake makes Chunks refuse the whole file, and nothing changes.

## Field semantics and bounds

### clients

```json
{"format": "chunks-setup", "version": 1, "profiles": [
  {"client": "qbittorrent", "label": "Home server", "address": "https://torrents.example.org/qbittorrent/"}
]}
```

One to 24 profiles. A file from you has exactly these three members in each.

- `client` is one of `rtorrent`, `qbittorrent`, `transmission`, `deluge`, `aria2`, `biglybt`.
- `label` is the person's own name for it, 1 to 100 characters, on one line.
- Chunks also reads sign-in members in files that a person makes or edits themselves. They are not for you: never write, ask for or accept `username`, `password` or `rpcSecret` in a profile, also when the person offers them. Leave them out, and Chunks asks for them on the device.
- `address` is an HTTPS address of at most 512 characters: host, optional port and path. No user name, password, query or fragment. HTTP is not accepted.

| Client | Address to use | Usual form |
|---|---|---|
| `rtorrent` | The ruTorrent page or the RPC address. Chunks looks for the usual RPC paths below a ruTorrent page. | `https://server.example/rutorrent/` |
| `qbittorrent` | The root of the Web UI | `https://server.example/qbittorrent/` |
| `transmission` | The RPC address | `https://server.example/transmission/rpc` |
| `deluge` | The JSON address of Deluge Web, not the daemon port | `https://server.example/deluge/json` |
| `aria2` | The JSON-RPC address | `https://server.example/jsonrpc` |
| `biglybt` | The RPC address of the web remote plugin | `https://server.example/transmission/rpc` |

The last column shows common paths, not facts about the person's server. A host or a reverse proxy can use another path. A client that is reachable only by HTTP or by a private protocol cannot be put in the file.

### signInHelp

An array of 1 to 48 rows, only together with `clients`:

```json
[{"client": "qbittorrent", "name": "Home server", "field": "password",
  "text": "Set in qBittorrent on that computer: Tools, Options, Web UI, Authentication.",
  "source": "https://github.com/qbittorrent/qBittorrent/wiki", "appliesTo": "qBittorrent 5"}]
```

- `client` and `name` must equal the `client` and `label` of one profile in this file.
- `field` is a sign-in field that this client has in Chunks: `username` or `password` for `rtorrent`, `qbittorrent`, `transmission` and `biglybt`; `password` or `daemon` for `deluge`; `rpcSecret` for `aria2`. One row for each client and field.
- `text` says where to find it, in at most 400 characters of plain text. Never the value itself, an account name or a hint at it.
- `source`, optional: a public HTTPS documentation page, at most 200 characters, without port, query or fragment. Chunks shows it as text and never opens it.
- `appliesTo`, optional: the version or service the advice is for, at most 60 characters.

Chunks shows its own guidance first and labels these rows as the file's suggestion.

### devicePreferences

One JSON string. Its first line is `Chunks device preferences v1`. Every further line is `id=value`, joined with `\n`. Include only the settings the person wants to set; all others stay as they are.

```json
"Chunks device preferences v1\nspeed.localDownload=2097152\nconditions.requireWifi=on"
```

Write each value exactly in the form that the list gives. Default is the value after a reset, not advice and not the person's current value.

{{preferences}}

### seedingRules

```json
{"format": "chunks-seeding-rules-v1", "rules": [
  {"name": "Example tracker", "template": {
    "format": "chunks-seeding-template-v1",
    "domains": ["tracker.example.org"], "privateOnly": null,
    "policy": {"ratio": "1.5", "minSeconds": 259200, "maxSeconds": null,
               "uploadBytes": null, "uploadUnit": null, "combine": "ANY"}}}
]}
```

One to 200 rules. Every member shown is required; use `null` for no value.

- `name`: null, or 1 to 120 characters.
- `domains`: 1 to 64 tracker host names, lower case, without address, port or path.
- `privateOnly`: true for private torrents only, false for public ones only, null for both.
- `ratio`: a decimal number above zero as text, or null for no ratio goal.
- `minSeconds`: whole hours in seconds (multiple of 3600), or null. The least time to seed before any stop condition counts.
- `maxSeconds`: whole days in seconds (multiple of 86400), or null. Stop after this time.
- `uploadBytes` and `uploadUnit`: both null, or a speed limit in bytes per second and the unit it is shown in: {{rate_units}}.
- `combine`: `ANY` stops at whichever of ratio and maximum time comes first, `ALL` only when both are reached.

### routingRules

An array of 1 to 200 rules. Earlier rules rank higher.

```json
[{"kind": "MOVIE", "minimumConfidence": 80,
  "conditions": [{"type": "MIN_SIZE", "value": "4294967296"}],
  "sendTo": {"type": "qbittorrent", "name": "Home server"}}]
```

Each rule has exactly these four members.

- `kind`: {{routing_kinds}}, or null for any kind. With null, at least one condition is required.
- `minimumConfidence`: 0 to 100, how sure Chunks must be about the kind.
- `conditions`: 0 to 16, and all of them must match. Every value is text of at most 256 characters.
- `sendTo`: null for this device, or the type and name of a client.

| Condition type | Value |
|---|---|
| `NAME_CONTAINS`, `NAME_EXCLUDES` | Words in the torrent's name |
| `NAME_ANY` | 2 to 16 of them, separated by commas |
| `DISPLAY_NAME` | The exact name given in the Add review |
| `FILE_EXTENSION`, `EVERY_EXTENSION` | One extension, such as `epub` |
| `EXTENSION_ANY` | 2 to 16 extensions, separated by commas |
| `FOLDER` | One folder name inside the torrent, without a slash |
| `TRACKER_HOST` | One host name |
| `TRACKER_ANY` | 2 to 16 host names, separated by commas |
| `MIN_SIZE`, `MAX_SIZE` | Bytes |
| `FILE_COUNT`, `MIN_FILES`, `MAX_FILES` | 1 to 2000 |
| `PRIVATE_TORRENT` | `yes` or `no` |

### completionTemplates

An array of 1 to 12 objects:

```json
[{"format": "chunks-completion-template-v1", "match": "ALL",
  "charging": true, "wifi": true, "unmetered": false, "minimumBattery": 0,
  "offerDeliveryReview": false, "utcHours": "01:00-06:00"}]
```

- `format`: `chunks-completion-template-v1` for a finished download, `chunks-download-error-template-v1` for a failed one.
- `match`: `ALL`, `ANY` or `NONE` of the conditions. `NONE` means that none of them may hold.
- `charging`, `wifi`, `unmetered`, `offerDeliveryReview`: true or false. `minimumBattery`: 0 to 100.
- Optional: `utcHours` as `HH:MM-HH:MM` in UTC, `minimumSelectedMiB` and `maximumSelectedMiB` as whole numbers of at least 1.

### discovery

```json
{"feeds": [{"name": "Example releases", "address": "https://example.org/releases.atom"}],
 "filters": ["example linux -beta"], "searches": ["example linux"]}
```

At least one of the three members, each not empty. Up to 50 feeds with a name of 1 to 80 characters, and up to 20 filters and 20 searches. Feed addresses must be public: an address with a passkey, a token, a user name or an unusual query refuses the whole file. A private feed is added in Chunks itself.

### proxies and peerProxy

```json
"proxies": [{"traffic": "MEDIA", "proxy": "socks5://proxy.example.org:1080"},
            {"server": "https://torrents.example.org", "proxy": "http://proxy.example.org:8080"}],
"peerProxy": "socks5://proxy.example.org:1080"
```

- `proxy` is `http://host:port` or `socks5://host:port`, without a sign-in.
- A row has either `traffic` or `server`. `server` is the HTTPS origin of a remote client, without a path. `traffic` is one of {{web_traffic}}.
- `peerProxy` is for torrent traffic of this device. Add `#peers` or `#trackers` to carry only that part.

## Interactions and precedence

- `signInHelp` needs `clients` in the same file.
- A rule with `sendTo` needs a client of that type and name. If the client is new, include it in `clients` with the same name. The person confirms or changes the destination when importing.
- Smart Routing suggests a destination. The person still reviews each Add.
- With `conditions.requireUnmetered` on, mobile data that Android calls metered stops transfers on this device. `conditions.requireWifi` is the stricter choice.
- Speed limits: `speed.network` limits and the speed calendar only take effect together with the normal limits, and the lowest value counts.
- A peer proxy and `network.localVpnRequired` exclude each other, and DHT cannot be turned on while a peer proxy is saved.
- `network.localVpnRequired` can be turned on by a file but not off.
- Seeding rules in the file are limits of Chunks, not proof of a tracker's requirements. A tracker's own rules page decides what is enough.

## State preservation and migration

- A file adds to or changes what the person selects. It never removes a client, a rule, a feed, a transfer or a file.
- Chunks shows current and new values before it changes a preference.
- Seeding rules arrive without a client. They do nothing until the person applies them to a client.
- Routing rules are added after the saved ones. Importing them does not turn Smart Routing on.
- Templates arrive unused. Proxies need their own choice each.
- Clients arrive as templates without a sign-in. Existing sign-ins stay.
- A part name from a newer version is counted and not used. Do not rely on this: use only the parts in this kit.
- Not in a file from you: usernames, passwords, tokens. Not in this format: folders, file access, notification, widget and lock settings, Smart Seeding assignments, naming rules, delivery rules, private feeds and indexers. Explain these as steps in Chunks and leave them out of the file.

## Worked valid and invalid examples

Valid, one client only:

```json
{{example:minimal.json}}
```

Valid, two clients with preferences and rules:

```json
{{example:household.json}}
```

Refused as a whole, with the reason:

- `"address": "http://192.0.2.10:8080"`: not HTTPS.
- `"address": "https://user:secret@server.example/"`: contains a sign-in.
- `"apiKey": "..."`, `"cookie": "..."` or `"daemon": "..."` in a profile: a member that no client has. `"username"` and `"password"` do not belong in a file from you either.
- `"client": "utorrent"`: not a supported client.
- `"speed.localDownload=2 MB"`: the value is not in the form of the table.
- `"minSeconds": 5000`: not a whole number of hours.
- `"kind": null` with empty `conditions`: a rule that would match everything.
- `signInHelp` for a client name that is not in `clients`.

## Agent clarification and safety

Start by telling the person, in your own words, that Chunks has asked you to help prepare a settings file, and what you need to know. Do not present app defaults or this kit as the person's own choices.

1. Find out what the person wants to set up. They may not know terms such as RPC. Ask which service or computer the torrent client runs on, how they open it now, how many clients there are and what to call them. Then ask about download, seeding, routing or other wishes only if they want them.
2. Look up what is public before you ask. Use the provider's or the client's own documentation for address forms. Keep apart what a source says, what the person says, what you infer and what is unknown. Never invent an address. Do not test an address or sign in anywhere.
3. Ask only for what is still open and matters. {{questions}}
4. Let the person correct answers. Resolve contradictions before you write the file. An unanswered question is not consent: leave the setting out.
5. Summarize the setup, your sources and what is still open. Then return the file.
6. If an address is unknown, leave that client out and explain how to add it in Chunks under Options, Connections. Do not use a placeholder address.

Never ask for or accept user names, passwords, RPC secrets, API keys, tokens, cookies, passkeys, private keys, account numbers, private torrent names or addresses, transfer lists, folder paths, or screenshots and logs that show them. If the person offers a secret, do not repeat it or put it in the file. Tell them to enter it only in Chunks, and to change it if it was shared by mistake.

Before you return the file, tell the person which sign-ins Chunks will ask for, what each is for and where to find it:

- rTorrent: the login of the ruTorrent page or of the host's RPC address.
- qBittorrent: the login of the Web UI.
- Transmission: the login for remote access, if one is set.
- Deluge: the password of the Web UI, not of the daemon. The daemon ID is optional.
- aria2: the value of `rpc-secret`, if one is set.
- BiglyBT: the login of the web remote.

Put the same directions in `signInHelp` where they fit. Say that they can come back to you for help with finding a sign-in, without sending it to you.

## Host import and recovery

Tell the person:

1. Save the file on the Android device.
2. In Chunks, open {{text:common.options}}, then {{text:options_categories.about_chunks}}, and press {{text:portable_settings_file.import_a_settings_file}}. Choose the file, or paste its text. {{text:common.connections}}, {{text:connection_destinations.more_offline_tools}}, {{text:portable_setup.import_setup}} accepts the same file..
3. Chunks reads the file on the device. Reading it changes nothing and contacts nobody.
4. Review each part and choose what to use.
5. For clients, press {{text:setup_completion.start}}. The screen {{text:setup_completion.title}} lists each client with the sign-in it needs. The person enters it there, checks it and saves it, one client at a time. A client that fails does not stop the others. If a person's own file already has a sign-in, Chunks shows its username, hides its password and asks only for what is missing. The rest can wait: the list stays in {{text:common.connections}} and is there again after a restart, without the typed sign-ins.
6. Seeding rules, routing rules and templates stay inactive until the person applies them.

If Chunks refuses the file, nothing was changed. Compare the file with this kit, correct it and return it again. Nothing in this file moves, starts or deletes a transfer.
