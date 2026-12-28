"""Verify the merged app boundaries after assembling debug and release APKs."""
from pathlib import Path
import unittest
from xml.etree import ElementTree

ANDROID = "{http://schemas.android.com/apk/res/android}"
ROOT = Path(__file__).resolve().parents[1] / "app/build/intermediates/merged_manifests"


class ManifestTest(unittest.TestCase):
    def check_variant(self, variant):
        manifest, = (ROOT / variant).glob("*/AndroidManifest.xml")
        app = ElementTree.parse(manifest).find("application")
        self.assertEqual(app.get(ANDROID + "allowBackup"), "false")
        receivers = {r.get(ANDROID + "name"): r for r in app.findall("receiver")}
        boot = receivers["com.ragbaz.bridge.BootReceiver"]
        self.assertEqual(boot.get(ANDROID + "exported"), "false")
        self.assertEqual({a.get(ANDROID + "name") for a in boot.findall("intent-filter/action")},
                         {"android.intent.action.BOOT_COMPLETED", "android.intent.action.MY_PACKAGE_REPLACED"})
        for name in ("Runtime", "Contacts", "SendSms", "FindPhone", "Oshi"):
            self.assertEqual(receivers[f"com.ragbaz.bridge.{name}Receiver"].get(ANDROID + "exported"), "true")
        for name, receiver in receivers.items():
            if receiver.get(ANDROID + "exported") == "true":
                self.assertEqual(receiver.get(ANDROID + "permission"), "android.permission.DUMP", name)
        services = {s.get(ANDROID + "name"): s for s in app.findall("service")}
        self.assertEqual(services["com.ragbaz.bridge.BridgeService"].get(ANDROID + "exported"), "false")
        self.assertEqual(services["com.ragbaz.bridge.DownloadJob"].get(ANDROID + "permission"),
                         "android.permission.BIND_JOB_SERVICE")

    def test_debug(self):
        self.check_variant("debug")

    def test_release(self):
        self.check_variant("release")


if __name__ == "__main__":
    unittest.main()
