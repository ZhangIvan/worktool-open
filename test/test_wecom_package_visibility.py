"""Manifest wiring regression, not a simulation of Android package visibility."""
import sys
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
NAME = '{http://schemas.android.com/apk/res/android}name'
MANIFEST = Path(sys.argv.pop()) if len(sys.argv) > 1 and sys.argv[-1].endswith('.xml') else ROOT / 'android/app/src/main/AndroidManifest.xml'


class WecomPackageVisibilityTest(unittest.TestCase):
    def test_exact_wecom_package_is_visible_without_broad_inventory_permission(self):
        manifest = ET.parse(MANIFEST).getroot()
        packages = [node.get(NAME) for node in manifest.findall('queries/package')]
        self.assertEqual(['com.tencent.wework'], packages)
        permissions = [node.get(NAME) for node in manifest.findall('uses-permission')]
        self.assertNotIn('android.permission.QUERY_ALL_PACKAGES', permissions)
        self.assertFalse(manifest.findall('queries/intent'))
        self.assertFalse(manifest.findall('queries/provider'))


if __name__ == '__main__':
    unittest.main()
