# Experimental iOS version compatibility

The normal download still uses iPhone14,7 iOS 27.2.1 (24B156). A fresh iPhone setup
can now attempt local iPhone14,7 IPSWs for iOS 18, 26 and other 27 builds. Choose
the existing local IPSW option; the experimental loader selects image members from
the manifest, requires the d27ap board and validates the extracted system version.
The regular fixed profile, image integrity checks and signature handling are unchanged.

This is an experimental import path, not a claim that older versions boot. No
existing installed root is replaced by the experimental Android option. Use a
separate test installation and do not erase an existing root for this experiment.

Inspect a local IPSW without touching installed data:

```sh
python3 scripts/inspect-ipsw.py /path/to/firmware.ipsw
python3 tests/host/test_inspect_ipsw.py
```

The inspector and manifest reader do not verify Apple signatures; archive and
image validation still run as before. Unsupported layouts are rejected. The
guest components, kernel interfaces, dyld cache, and GPU need version-specific
testing. In particular several guest build scripts target iOS 27.0; do not label
older versions supported until boot, guest ABI and service tests pass.
