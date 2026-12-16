// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"archive/zip"
	"fmt"
	"io"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"slices"
	"strings"

	"github.com/blacktop/go-plist"
)

const manifestLimit = 16 << 20

type legacyVersion struct {
	Version string
	Build   string
}

type legacyManifest struct {
	ProductVersion string
	ProductBuildVersion string
	SupportedProductTypes []string
	BuildIdentities []struct {
		Info struct {
			DeviceClass string
		}
		Manifest map[string]struct {
			Info struct {
				Path string
			}
		}
	}
}

var experimentalVersion = regexp.MustCompile(`^(18|26|27)\.[0-9]+(\.[0-9]+)?$`)
var experimentalBuild = regexp.MustCompile(`^(22|23|24)[A-Z][0-9]+[a-z]?$`)
var imageName = regexp.MustCompile(`^[A-Za-z0-9_-]+\.dmg(\.aea)?$`)

func openExperimentalPhoneIPSW(f *os.File) (firmwareSet, *localIPSW, *legacyVersion, error) {
	size, err := f.Seek(0, io.SeekEnd)
	if err != nil {
		return firmwareSet{}, nil, nil, err
	}
	return parseExperimentalPhoneIPSW(f, size)
}

func parseExperimentalPhoneIPSW(source io.ReaderAt, size int64) (firmwareSet, *localIPSW, *legacyVersion, error) {
	fail := func(err error) (firmwareSet, *localIPSW, *legacyVersion, error) {
		return firmwareSet{}, nil, nil, fmt.Errorf("experimental IPSW: %w", err)
	}
	z, err := zip.NewReader(source, size)
	if err != nil {
		return fail(err)
	}
	entries := make(map[string]*zip.File, len(z.File))
	for _, f := range z.File {
		if entries[f.Name] != nil {
			return fail(fmt.Errorf("duplicate archive entry %q", f.Name))
		}
		entries[f.Name] = f
	}
	m := entries["BuildManifest.plist"]
	if m == nil || m.UncompressedSize64 == 0 || m.UncompressedSize64 > manifestLimit {
		return fail(fmt.Errorf("missing or oversized BuildManifest.plist"))
	}
	r, err := m.Open()
	if err != nil { return fail(err) }
	raw, err := io.ReadAll(io.LimitReader(r, manifestLimit+1))
	r.Close()
	if err != nil { return fail(err) }
	if len(raw) > manifestLimit { return fail(fmt.Errorf("manifest exceeds size limit")) }
	var manifest legacyManifest
	if _, err := plist.Unmarshal(raw, &manifest); err != nil { return fail(err) }
	v, b := manifest.ProductVersion, manifest.ProductBuildVersion
	if !experimentalVersion.MatchString(v) || !experimentalBuild.MatchString(b) ||
		!slices.Contains(manifest.SupportedProductTypes, phoneDevice) {
		return fail(fmt.Errorf("expected iPhone 14 (iPhone14,7) iOS 18, 26 or 27 firmware"))
	}
	if (strings.HasPrefix(v, "18.") && !strings.HasPrefix(b, "22")) ||
		(strings.HasPrefix(v, "26.") && !strings.HasPrefix(b, "23")) ||
		(strings.HasPrefix(v, "27.") && !strings.HasPrefix(b, "24")) {
		return fail(fmt.Errorf("inconsistent version and build"))
	}
	if v == "27.2.1" || b == "24B156" {
		return fail(fmt.Errorf("the standard firmware must pass the original fixed-profile validation"))
	}
	var fw firmwareSet
	found := false
	for _, id := range manifest.BuildIdentities {
		if !strings.EqualFold(id.Info.DeviceClass, "d27ap") { continue }
		system := id.Manifest["OS"].Info.Path
		cryptex := id.Manifest["Cryptex1,SystemOS"].Info.Path
		dt := id.Manifest["DeviceTree"].Info.Path
		if !imageName.MatchString(system) || !imageName.MatchString(cryptex) ||
			system == cryptex || dt != deviceTreeDir + deviceTree {
			continue
		}
		s, c, d := entries[system], entries[cryptex], entries[dt]
		if s == nil || c == nil || d == nil { continue }
		if s.UncompressedSize64 == 0 || s.UncompressedSize64 > 32<<30 ||
			c.UncompressedSize64 == 0 || c.UncompressedSize64 > 32<<30 ||
			d.UncompressedSize64 == 0 || d.UncompressedSize64 > 1<<20 {
			return fail(fmt.Errorf("invalid firmware member size"))
		}
		candidate := firmwareSet{size, system, s.UncompressedSize64, cryptex, c.UncompressedSize64,
			"", 0, path.Base(dt), d.UncompressedSize64}
		if found && candidate != fw {
			return fail(fmt.Errorf("ambiguous iPhone 14 build identities"))
		}
		fw, found = candidate, true
	}
	if !found { return fail(fmt.Errorf("no complete supported d27ap image layout in manifest")) }
	archive, err := parseLocalIPSW(source, size, fw.members())
	if err != nil { return fail(err) }
	return fw, archive, &legacyVersion{v, b}, nil
}

func (v *legacyVersion) checkRoot(root string) error {
	raw, err := os.ReadFile(filepath.Join(root, "System/Library/CoreServices/SystemVersion.plist"))
	if err != nil { return fmt.Errorf("system version: %w", err) }
	var actual struct {
		ProductVersion string
		ProductBuildVersion string
	}
	if _, err := plist.Unmarshal(raw, &actual); err != nil { return err }
	if actual.ProductVersion != v.Version || actual.ProductBuildVersion != v.Build {
		return fmt.Errorf("system image version does not match IPSW manifest")
	}
	return nil
}
