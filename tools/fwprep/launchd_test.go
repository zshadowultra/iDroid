package main

import (
	"os"
	"path/filepath"
	"reflect"
	"testing"

	"github.com/blacktop/go-plist"
)

func TestEnsureOwnJobs(t *testing.T) {
	root := t.TempDir()
	xpc := filepath.Join(root, "System/Library/xpc")
	if err := os.MkdirAll(xpc, 0o755); err != nil {
		t.Fatal(err)
	}
	cache := filepath.Join(xpc, "launchd.plist")
	firmware := map[string]any{"Label": "com.apple.lsd", "Program": "/usr/libexec/lsd"}
	if err := writePlist(cache, map[string]any{"LaunchDaemons": map[string]any{
		"/System/Library/LaunchDaemons/com.apple.lsd.plist": firmware}}); err != nil {
		t.Fatal(err)
	}
	if err := ensureOwnJobs(root); err != nil {
		t.Fatal(err)
	}
	raw, err := os.ReadFile(cache)
	if err != nil {
		t.Fatal(err)
	}
	var doc map[string]any
	if _, err := plist.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	lds := doc["LaunchDaemons"].(map[string]any)
	if !reflect.DeepEqual(lds[installerJobKey], installerJob()) {
		t.Errorf("installer job = %#v", lds[installerJobKey])
	}
	if !reflect.DeepEqual(lds["/System/Library/LaunchDaemons/com.apple.lsd.plist"], firmware) {
		t.Errorf("firmware job changed: %#v", lds["/System/Library/LaunchDaemons/com.apple.lsd.plist"])
	}

	// Once there, the cache is left as it is.
	st, _ := os.Stat(cache)
	if err := os.Chtimes(cache, st.ModTime().Add(-3600e9), st.ModTime().Add(-3600e9)); err != nil {
		t.Fatal(err)
	}
	before, _ := os.Stat(cache)
	if err := ensureOwnJobs(root); err != nil {
		t.Fatal(err)
	}
	after, _ := os.Stat(cache)
	if !after.ModTime().Equal(before.ModTime()) {
		t.Error("the cache was written again")
	}
}

func TestEnsureOwnJobsNoCache(t *testing.T) {
	if err := ensureOwnJobs(t.TempDir()); err != nil {
		t.Fatal(err)
	}
}

func TestPruneLaunchdLowRamProfile(t *testing.T) {
	root := t.TempDir()
	xpc := filepath.Join(root, "System/Library/xpc")
	if err := os.MkdirAll(xpc, 0o755); err != nil {
		t.Fatal(err)
	}
	cache := filepath.Join(xpc, "launchd.plist")
	sample := map[string]any{
		"LaunchDaemons": map[string]any{
			"/System/Library/LaunchDaemons/com.apple.SpringBoard.plist": map[string]any{
				"Label": "com.apple.SpringBoard", "RunAtLoad": true, "KeepAlive": true,
			},
			"/System/Library/LaunchDaemons/com.apple.iconservices.iconservicesagent.plist": map[string]any{
				"Label": "com.apple.iconservices.iconservicesagent", "RunAtLoad": true,
			},
			"/System/Library/LaunchDaemons/com.apple.bluetoothd.plist": map[string]any{
				"Label": "com.apple.bluetoothd", "RunAtLoad": true,
			},
			"/System/Library/LaunchDaemons/com.apple.nanoregistryd.plist": map[string]any{
				"Label": "com.apple.nanoregistryd", "RunAtLoad": true,
			},
			"/System/Library/LaunchDaemons/com.apple.chronod.plist": map[string]any{
				"Label": "com.apple.chronod", "RunAtLoad": true,
			},
			"/System/Library/LaunchDaemons/com.apple.AccessibilityUIServer.plist": map[string]any{
				"Label": "com.apple.AccessibilityUIServer", "RunAtLoad": true,
			},
			"/System/Library/LaunchDaemons/com.apple.sharingd.plist": map[string]any{
				"Label": "com.apple.sharingd", "RunAtLoad": true,
			},
			"/System/Library/LaunchDaemons/com.apple.ClarityBoard.plist": map[string]any{
				"Label": "com.apple.ClarityBoard", "RunAtLoad": true,
			},
			"/System/Library/LaunchDaemons/com.apple.diagnosticd.plist": map[string]any{
				"Label": "com.apple.diagnosticd", "RunAtLoad": true,
			},
			"/System/Library/LaunchDaemons/com.apple.audioaccessoryd.plist": map[string]any{
				"Label": "com.apple.audioaccessoryd", "RunAtLoad": true,
			},
			"/System/Library/LaunchDaemons/com.apple.heard.plist": map[string]any{
				"Label": "com.apple.heard", "RunAtLoad": true,
			},
		},
	}
	if err := writePlist(cache, sample); err != nil {
		t.Fatal(err)
	}

	// Low-RAM (minimalServices=false): ClarityBoard, diagnosticd, audioaccessoryd+heard pruned;
	// Tier-0 (SpringBoard, NanoRegistry, chronod) AND Tier-0.5 (AssistiveTouch, Share Sheet) kept!
	if err := pruneLaunchdCache(root, true, false); err != nil {
		t.Fatal(err)
	}
	raw, err := os.ReadFile(cache)
	if err != nil {
		t.Fatal(err)
	}
	var doc map[string]any
	if _, err := plist.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	lds := doc["LaunchDaemons"].(map[string]any)
	for _, mustKeep := range []string{
		"/System/Library/LaunchDaemons/com.apple.SpringBoard.plist",
		"/System/Library/LaunchDaemons/com.apple.iconservices.iconservicesagent.plist",
		"/System/Library/LaunchDaemons/com.apple.bluetoothd.plist",
		"/System/Library/LaunchDaemons/com.apple.nanoregistryd.plist",
		"/System/Library/LaunchDaemons/com.apple.chronod.plist",
		"/System/Library/LaunchDaemons/com.apple.AccessibilityUIServer.plist",
		"/System/Library/LaunchDaemons/com.apple.sharingd.plist",
	} {
		if _, ok := lds[mustKeep]; !ok {
			t.Errorf("Tier-0 / default Tier-0.5 job missing in Low-RAM mode: %s", mustKeep)
		}
	}
	for _, mustDrop := range []string{
		"/System/Library/LaunchDaemons/com.apple.ClarityBoard.plist",
		"/System/Library/LaunchDaemons/com.apple.diagnosticd.plist",
		"/System/Library/LaunchDaemons/com.apple.audioaccessoryd.plist",
		"/System/Library/LaunchDaemons/com.apple.heard.plist",
	} {
		if _, ok := lds[mustDrop]; ok {
			t.Errorf("Low-RAM bloat job not pruned: %s", mustDrop)
		}
	}

	// Opt-in Minimal Services mode: AssistiveTouch & Share Sheet pruned while Tier-0 remains intact.
	if err := pruneLaunchdCache(root, true, true); err != nil {
		t.Fatal(err)
	}
	raw, _ = os.ReadFile(cache)
	doc = nil
	if _, err := plist.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	lds = doc["LaunchDaemons"].(map[string]any)
	for _, mustDrop := range []string{
		"/System/Library/LaunchDaemons/com.apple.AccessibilityUIServer.plist",
		"/System/Library/LaunchDaemons/com.apple.sharingd.plist",
	} {
		if _, ok := lds[mustDrop]; ok {
			t.Errorf("Minimal Services failed to prune Tier-0.5 job: %s", mustDrop)
		}
	}

	// Switch back to Standard mode: .orig restores ClarityBoard, AssistiveTouch, and Share Sheet cleanly.
	if err := pruneLaunchdCache(root, false, false); err != nil {
		t.Fatal(err)
	}
	raw, _ = os.ReadFile(cache)
	doc = nil
	if _, err := plist.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	lds = doc["LaunchDaemons"].(map[string]any)
	if _, ok := lds["/System/Library/LaunchDaemons/com.apple.ClarityBoard.plist"]; !ok {
		t.Errorf("Standard mode failed to restore ClarityBoard from launchd.plist.orig")
	}
	if _, ok := lds["/System/Library/LaunchDaemons/com.apple.sharingd.plist"]; !ok {
		t.Errorf("Standard mode failed to restore sharingd from launchd.plist.orig")
	}
}
