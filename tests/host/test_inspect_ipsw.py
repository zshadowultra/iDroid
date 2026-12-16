# SPDX-License-Identifier: GPL-3.0-or-later
import importlib.util
import pathlib
import plistlib
import tempfile
import unittest
import zipfile

SCRIPT = pathlib.Path(__file__).resolve().parents[2] / "scripts" / "inspect-ipsw.py"
spec = importlib.util.spec_from_file_location("inspect_ipsw", SCRIPT)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class InspectIPSWTest(unittest.TestCase):
    def test_versions(self):
        with tempfile.TemporaryDirectory() as folder:
            p = pathlib.Path(folder) / "sample.ipsw"
            for version, build, products, expected in [
                ("27.2.1", "24B156", ["iPhone14,7"], True),
                ("27.2.1", "24B156", ["iPhone15,2"], False),
                ("27.0", "24A123", ["iPhone14,7"], False),
                ("26.0", "23A123", ["iPhone14,7"], False),
                ("18.0", "22A123", ["iPhone14,7"], False),
            ]:
                with self.subTest(version=version, products=products):
                    with zipfile.ZipFile(p, "w") as z:
                        z.writestr("BuildManifest.plist", plistlib.dumps({
                            "ProductVersion": version,
                            "ProductBuildVersion": build,
                            "SupportedProductTypes": products,
                        }))
                    self.assertEqual(module.inspect(p)["known_phone_profile"], expected)

    def test_missing_manifest(self):
        with tempfile.TemporaryDirectory() as folder:
            p = pathlib.Path(folder) / "sample.ipsw"
            with zipfile.ZipFile(p, "w"):
                pass
            with self.assertRaises(ValueError):
                module.inspect(p)


if __name__ == "__main__":
    unittest.main()
