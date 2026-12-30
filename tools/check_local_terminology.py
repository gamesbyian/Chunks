#!/usr/bin/env python3
"""Guard the Local Device execution identity without banning hardware terminology."""
from pathlib import Path
import re
import sys

SOURCES = ("app/src/main/java", "app/src/test/java", "app/src/androidTest/java")
MAIN = "app/src/main/java/io/github/gamesbyian/chunks/"
TEST = "app/src/test/java/io/github/gamesbyian/chunks/"
LEGACY_NAME = re.compile(r"\b(?:Phone[A-Z]\w*|phone[A-Z]\w*|PHONE_[A-Z0-9_]+)\b")
LEGACY_ID = re.compile(r'\bEnvironmentId\s*\(\s*"phone"\s*\)|\bconst\s+val\s+\w+\s*(?::\s*String\s*)?=\s*"phone"')
# Physical handset-wide bandwidth/charging policy, not a Local-only runtime.
# Keep exceptions exact and path-scoped. In particular, the remote monitor's
# phoneCharging/phoneUnmetered keys are persisted and must not be renamed here.
PHYSICAL_NAMES = {
    MAIN + "Aria2Settings.kt": {"PhoneSpeedRuleSection"},
    MAIN + "BiglyLimitDialog.kt": {"PhoneSpeedRuleSection"},
    MAIN + "NativeBandwidthSettings.kt": {"PhoneSpeedRuleSection"},
    MAIN + "PhoneSpeedRules.kt": {"PhoneSpeedRules", "PhoneSpeedRuleSection", "PhoneSpeedRuleForm"},
    MAIN + "RemoteBackgroundMonitor.kt": {"phoneCharging", "phoneUnmetered"},
    MAIN + "RemoteBackgroundMonitorSection.kt": {"phoneCharging", "phoneUnmetered"},
    MAIN + "RemotePolicyLoop.kt": {"PhoneSpeedRules"},
    MAIN + "TemporarySpeedMode.kt": {"PhoneSpeedRules"},
    MAIN + "TimedLimits.kt": {"PhoneSpeedRules"},
    TEST + "DeviceRuleOtherClientsInteropTest.kt": {"PhoneSpeedRules"},
    TEST + "PhoneSpeedRulesTest.kt": {"PhoneSpeedRulesTest", "PhoneSpeedRules", "phoneRule"},
}
PHYSICAL_FILES = {MAIN + "PhoneSpeedRules.kt", TEST + "PhoneSpeedRulesTest.kt"}
EXPECTED = {
    MAIN + "model/UnifiedTransferCatalog.kt": 'const val LOCAL_VALUE = "local"',
    MAIN + "model/EnvironmentSnapshots.kt": "EnvironmentId(EnvironmentId.LOCAL_VALUE)",
    MAIN + "seeding/LocalSeeding.kt": "const val ENVIRONMENT = EnvironmentId.LOCAL_VALUE",
    MAIN + "SeedingRulesScreen.kt": "const val LOCAL_ID = EnvironmentId.LOCAL_VALUE",
}


def inspect(root):
    paths = [p for source in SOURCES for p in (root / source).rglob("*.kt")]
    bad = []
    for path in paths:
        rel = path.relative_to(root).as_posix()
        source = path.read_text(encoding="utf8")
        names = set(LEGACY_NAME.findall(source)) - PHYSICAL_NAMES.get(rel, set())
        if names:
            bad.append(f"{rel}: legacy names: {', '.join(sorted(names))}")
        if "Phone" in path.name and rel not in PHYSICAL_FILES:
            bad.append(f"{rel}: legacy filename")
        if LEGACY_ID.search(source):
            bad.append(f"{rel}: legacy phone execution ID")
    for rel, snippet in EXPECTED.items():
        file = root / rel
        if not file.exists() or snippet not in file.read_text(encoding="utf8"):
            bad.append(rel + ": missing canonical local execution ID")
    return len(paths), sorted(bad)


def main():
    count, bad = inspect(Path(__file__).resolve().parents[1])
    if bad:
        print("Legacy Phone-named runtime paths remain:")
        print("\n".join(" - " + p for p in bad))
        return 1
    print(f"Canonical Local Device naming passed across {count} Kotlin sources.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
