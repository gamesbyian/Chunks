# Chunks browser peer

An optional static page for two WebRTC browsers. No Android listener, native tracker change or hosted service is included. Use a trusted dedicated HTTPS origin without third-party scripts or analytics. Configure the server to deny framing with the CSP header `frame-ancestors 'none'` and serve .mjs as JavaScript. The page and the browser can read files selected for seeding.

1. Run `python3 build.py` here. Serve only the resulting `dist/` directory. No npm install is needed for deployment.
2. In Chunks, create one public V1 file up to 64 MiB. Open More sharing options and Check browser compatibility. Send the browser peer code, a cropped PNG screenshot of its QR code, or the tracker-free .torrent to the recipient. Select just one. QR decoding happens locally without camera access. PNGs must be at most 8 MiB, 8 million pixels and 4096 pixels per side.
3. Both peers open the trusted page and supply the same definition and trusted WSS WebTorrent tracker, including its path. No sign-in tokens, query parameters, STUN or TURN services. Use your own compatible tracker or one whose exposure terms you accept.
4. Choose Seed on the device with the original file and Receive on the other. Check locally, compare hashes and approve each connection. Keep both pages visible. Some networks cannot connect directly. Only verified receipt confirms transfer. Save the bytes as a binary file and inspect them before opening.
5. Stop on either page to end that session. Public peers may retain or redistribute data. Closing a session cannot withdraw existing copies.

To recheck a downloaded file without contacting a tracker, choose Verify a file offline. Select the saved bytes and the original definition or code. Compare the displayed V1 hash through a trusted channel. This checks every piece against the supplied definition without joining a swarm.

The build verifies exact registry tarball SHA-256 hashes for [WebTorrent 3.0.21](https://www.npmjs.com/package/webtorrent/v/3.0.21) and [memory-chunk-store 1.3.5](https://www.npmjs.com/package/memory-chunk-store/v/1.3.5). Their MIT licenses accompany the output. The build also pins the unmodified [jsQR 1.4.0](https://www.npmjs.com/package/jsqr/v/1.4.0) browser bundle and includes its Apache 2.0 license. WebTorrent uses its unmodified browser distribution. The store uses the native microtask scheduler and an ES module export. The Node dependency audit flags GHSA-2p57-rm9w-gvfp in ip.isPublic. The browser bundle source map excludes that Node module. The test tracker binds only to loopback.

The test PNG uses the Android browser-peer-code.txt fixture encoded with ZXing Core 3.5.4 QRCodeWriter defaults and seven pixels per module. For the optional integration test use Node 24 and OpenSSL. After building, run `npm ci --ignore-scripts`, `npx playwright install firefox` and `npm test` in test/. Only the disposable test browser contexts accept the ephemeral loopback certificate and enable loopback ICE.
