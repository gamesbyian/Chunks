#!/usr/bin/env bash
# Filter the installed artwork witness. Raw logcat never enters the receipt.
safe_artwork_diagnostics() {
  grep -Eo 'CHUNKS_SAFE_DIAG (artwork-toggle attempted=(true|false) callbacks=[0-3]|artwork-toggle-ready focused=(true|false|unavailable)|artwork-readback category=(timeout|assertion|illegal-state|other) lifecycle=(DESTROYED|INITIALIZED|CREATED|STARTED|RESUMED|unavailable) focused=(true|false|unavailable) optedOut=(true|false|unavailable) nodes=([0-3]|unavailable) renderedOff=(true|false|unavailable)|artwork-details lifecycle=(DESTROYED|INITIALIZED|CREATED|STARTED|RESUMED|unavailable) snapshot=(true|false) matching=[0-3] actionable=[0-3] inRoot=([0-3]|unavailable)|artwork-toggle-host mounts=[0-3] disposals=[0-3] roots=([0-3]|unavailable) tagged=([0-3]|unavailable) labelled=([0-3]|unavailable)|artwork-details-host mounts=[0-3] disposals=[0-3] roots=([0-3]|unavailable) choose=([0-3]|unavailable) edit=([0-3]|unavailable))$' |
    tail -n 8 || true
}
