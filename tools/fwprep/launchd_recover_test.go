// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"os"
	"path/filepath"
	"testing"
)

// A crash can leave a renamed multi-MB file zero-filled while its neighbour is whole
// (#1200). launchd.plist.orig is written the same way, so a later prune must not fail on
// it while the cache still holds the firmware launchd list: that is a boot that cannot
// start (#1002, whose fwprep-job.log has the text parser error at line 0 character 0).
func TestPruneLaunchdCacheRecoversFromZeroedOrig(t *testing.T) {
	root := t.TempDir()
	xpc := filepath.Join(root, "System/Library/xpc")
	if err := os.MkdirAll(xpc, 0o755); err != nil {
		t.Fatal(err)
	}
	cache := filepath.Join(xpc, "launchd.plist")
	if err := writePlist(cache, map[string]any{
		"LaunchDaemons": map[string]any{
			"/System/Library/LaunchDaemons/com.apple.chronod.plist": map[string]any{
				"Label":        "com.apple.chronod",
				"RunAtLoad":    true,
				"MachServices": map[string]any{"com.apple.chronoservices": true},
			},
		},
		"AppExtensions": map[string]any{},
	}); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(cache+".orig", make([]byte, 8192), 0o644); err != nil {
		t.Fatal(err)
	}

	if err := pruneLaunchdCache(root); err != nil {
		t.Fatalf("prune with a zeroed .orig and a whole cache: %v", err)
	}
	if !validBinaryPlist(cache) {
		t.Fatal("launchd.plist is not a valid binary plist after the prune")
	}
	if !validBinaryPlist(cache + ".orig") {
		t.Fatal("launchd.plist.orig was not made whole again")
	}
	// The next prune reads .orig, so it must be usable.
	if err := pruneLaunchdCache(root); err != nil {
		t.Fatalf("second prune: %v", err)
	}

	// With both copies unreadable there is nothing to recover from, and that stays an error.
	for _, path := range []string{cache, cache + ".orig"} {
		if err := os.WriteFile(path, make([]byte, 8192), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	if err := pruneLaunchdCache(root); err == nil {
		t.Fatal("expected an error when both launchd.plist and .orig are unreadable")
	}
}
