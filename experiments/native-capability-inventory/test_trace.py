"""Unit checks of the join only. For packaged facts run trace.py on a real APK."""
import importlib.util
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location("packaged_trace", Path(__file__).with_name("trace.py"))
trace = importlib.util.module_from_spec(spec)
spec.loader.exec_module(trace)


class TraceTest(unittest.TestCase):
    def setUp(self):
        self.inventory = [
            "apk-sha256\tfirst", "jni\tname",
            "metric\tnet.recv_bytes\t0\t0", "metric\tpeer.num_peers_connected\t1\t1",
            "flag\torg.libtorrent4j.TorrentFlags.PAUSED",
            "setting\tbool_types\tenable_dht\t9", "setting\tint_types\tactive_limit\t10",
            "setting\tint_types\tactive_seeds\t11", "verification\tapk-and-assets",
        ]
        prefix = "site\tapp\tclasses.dex\tEngine.kt\tLTest;->read()V\t23\t16\t"
        self.rows = [
            "packaged-jni\tname",
            "accessor\tLorg/libtorrent4j/SettingsPack;->get()Z\tLorg/libtorrent4j/swig/settings_pack$bool_types;->enable_dht:Ltest;",
            prefix + "invoke-virtual\tLorg/libtorrent4j/SettingsPack;->get()Z",
            prefix + "sget-object\tLorg/libtorrent4j/TorrentFlags;->PAUSED:Ltest;",
            prefix + "sget-object\tLorg/libtorrent4j/swig/settings_pack$int_types;->active_limit:Ltest;",
            "metric-summary\t2\t0",
            "dex-summary\t1\t10\t3",
        ]

    def test_classification_distinguishes_wrapper_and_direct(self):
        result = trace.classify(self.inventory, self.rows, "first", 1)
        self.assertEqual(result, [
            "flag-use\torg.libtorrent4j.TorrentFlags.PAUSED\tdirect",
            "metric-use\tnet.recv_bytes\tunobserved",
            "metric-use\tpeer.num_peers_connected\tunobserved",
            "setting-use\tbool_types\tenable_dht\tcalled-wrapper",
            "setting-use\tint_types\tactive_limit\tdirect",
            "setting-use\tint_types\tactive_seeds\tunobserved",
        ])

    def test_require_matching_complete_inventory(self):
        for rows in (self.inventory[:-1], self.inventory[1:], ["apk-sha256\tsecond"] + self.inventory[1:]):
            with self.assertRaises(ValueError):
                trace.classify(rows, self.rows, "first", 1)

    def test_refuse_changed_jni_duplicate_and_incomplete_dex(self):
        for rows in (self.rows[1:], self.rows[:1] + self.rows, self.rows[:-1], self.rows[:2] + self.rows[3:]):
            with self.assertRaises(ValueError):
                trace.classify(self.inventory, rows, "first", 1)
        with self.assertRaises(ValueError):
            trace.classify(self.inventory, self.rows, "first", 2)

    def test_unknown_setting_is_not_silently_dropped(self):
        with self.assertRaises(ValueError):
            trace.classify([row for row in self.inventory if "active_limit" not in row], self.rows, "first", 1)

    def test_metric_sites_distinguish_app_and_other_packages(self):
        prefix = "metric-site\t{}\tclasses.dex\tEngine.kt\tLTest;->read()V\t23\t16\t"
        sites = [prefix.format("app") + "const-string/jumbo\tnet.recv_bytes",
                 prefix.format("other") + "const-string\tpeer.num_peers_connected",
                 "metric-summary\t2\t2"]
        self.assertEqual(trace.metric_usage(self.inventory, sites), [
            "metric-use\tnet.recv_bytes\tliteral",
            "metric-use\tpeer.num_peers_connected\tunobserved",
        ])
        for invalid in (sites[1:], sites[:-1], sites + sites[-1:],
                        [sites[0].replace("recv", "other"), *sites[1:]]):
            with self.assertRaises(ValueError):
                trace.metric_usage(self.inventory, invalid)

    def test_invalid_metrics_do_not_become_search_terms(self):
        for extra in ("metric\tnet.recv_bytes\t2\t0", "metric\tdht.test\t1\t0",
                      "metric\tdht.test\t3\t1", "metric\tbad name\t2\t0", "metric\tdht.test\t2\t2"):
            with self.assertRaises(ValueError):
                trace.metric_names(self.inventory + [extra])
        with self.assertRaises(ValueError):
            trace.metric_names([])
