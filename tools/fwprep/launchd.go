package main

import (
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"reflect"

	"github.com/blacktop/go-plist"
)

// Bump whenever launchdDisabledLabels, launchdLowRamDisabledLabels,
// launchdMinimalServicesDisabledLabels, launchdDisabledAppExtensions, or
// launchdCoreKeepLabels changes so existing roots automatically re-prune from
// launchd.plist.orig on the next `fwprep data` or `fwprep job`.
const (
	launchdPruneVersionStd       = "p1-2-v6-std\n"
	launchdPruneVersionStdMin    = "p1-2-v6-std-min\n"
	launchdPruneVersionLowRam    = "p1-2-v6-lowram\n"
	launchdPruneVersionLowRamMin = "p1-2-v6-lowram-min\n"
)

func pruneVersionFor(lowRam, minimalServices bool) string {
	switch {
	case lowRam && minimalServices:
		return launchdPruneVersionLowRamMin
	case lowRam:
		return launchdPruneVersionLowRam
	case minimalServices:
		return launchdPruneVersionStdMin
	default:
		return launchdPruneVersionStd
	}
}

// Tier-0.5 opt-in Minimal Services pruning list: AssistiveTouch & Share Sheet.
// Kept ENABLED by default across all tiers (resolving #88/#117/#471); pruned ONLY when
// the user explicitly enables the "Minimal Services" toggle in Settings (`-minimal-services`).
var launchdMinimalServicesDisabledLabels = []string{
	"com.apple.AccessibilityUIServer",
	"com.apple.accessibility.axassetsd",
	"com.apple.sharingd",
}

// Additional non-essential daemons pruned ONLY when the 8 GB Low-RAM profile is active.
// Never includes Tier-0 boot-critical jobs (SpringBoard, backboardd, runningboardd, lsd,
// iconservicesagent, containermanagerd, audiomxd, nanoregistryd, chronod, dev.idroid.installd)
// or retry-loop-sensitive jobs. audioaccessoryd + heard are ALWAYS paired together (#361).
var launchdLowRamDisabledLabels = []string{
	"com.apple.ClarityBoard",
	"com.apple.checkerboard",
	"com.apple.devicerecoveryassistant",
	"com.apple.dhcp6d",
	"com.apple.sntpd",
	"com.apple.diagnosticd",
	"com.apple.storekitd",
	"com.apple.itunescloudd",
	"com.apple.corespotlightd",
	"com.apple.mediaremoted",
	"com.apple.AssetCacheLocatorService",
	"com.apple.geod",
	"com.apple.tipsd",
	"com.apple.weatherd",
	"com.apple.stocks.daemon",
	"com.apple.audioaccessoryd",
	"com.apple.heard",
}

// Daemons disabled in /private/var/db/com.apple.xpc.launchd/disabled.plist and removed
// from /System/Library/xpc/launchd.plist. Covers hardware drivers absent on Android,
// Apple Watch/Vision companion services, always-crashing daemons, background telemetry /
// proactive / Duet schedulers, and non-essential system services (HomeKit, Siri/AI,
// cellular/telephony, iCloud/Apple ID/Store/Wallet, Find My/Health, Screen Time/MDM,
// Continuity/AirDrop, Spotlight) that no foreground iOS app depends on.
//
// Boot-critical jobs (nanoregistryd, nanoregistrylaunchd, chronod) and Tier-0.5 user
// features (AccessibilityUIServer, accessibility.axassetsd, sharingd) are NOT here.
var launchdDisabledLabels = []string{
	// Absent SEP DRM, IOWatchdog, NVMe panic dump, CoreDevice TCP pairing.
	"com.apple.fairplayd.H2",
	"com.apple.watchdogd",
	"com.apple.DumpPanic",
	"com.apple.dt.remotepairingdeviced",

	// Apple Watch / Vision / companion sync (includes crash-looping replicatord).
	// Note: com.apple.nanoregistryd & com.apple.nanoregistrylaunchd stay in Tier-0 (#43).
	"com.apple.nanoprefsyncd.2",
	"com.apple.wcd",
	"com.apple.pairedsyncd",
	"com.apple.bulletindistributord",
	"com.apple.brook.brookcompaniond",
	"com.apple.nanophone",
	"com.apple.magicswitchd.companion",
	"com.apple.companioninferenceserviced",
	"com.apple.replicatord",
	"com.apple.nanotimekitcompaniond",
	"com.apple.watchpresenced",
	"com.apple.visioncompaniond",

	// Hardware / firmware / accessory / UWB / NFC / camera ISP updaters absent on Android.
	"com.apple.iomfb_bics_daemon",
	"com.apple.iomfb_fdr_loader",
	"com.apple.mtmergeprops",
	"com.apple.batterytrapd",
	"com.apple.peakpowermanagerd",
	"com.apple.accessoryupdaterd",
	"com.apple.driverkitd",
	"com.apple.appleh13camerad",
	"com.apple.dietappleh13camerad",
	"com.apple.uarpassetmanagerd",
	"com.apple.uarpd",
	"com.apple.uarphidd",
	"com.apple.uarppersonalizationd",
	"com.apple.usbsmartcardreaderd",
	"com.apple.retimerd",
	"com.apple.ioupsd",
	"com.apple.wifiFirmwareLoader",
	"com.apple.corerepaird",
	"com.apple.sensorkitd",
	"com.apple.SensorKitALSHelper",
	"com.apple.facemetricsd",
	"com.apple.nearbyd",
	"com.apple.wirelessinsightsd",
	"com.apple.accessoryd",
	"com.apple.caraccessoryd",
	"com.apple.dockaccessoryd",
	"com.apple.nfcd",

	// OTA / crash reporters / daemons that immediately brk on unsupported host features.
	"com.apple.OTACrashCopier",
	"com.apple.mobile.softwareupdated",
	"com.apple.DumpBasebandCrash",
	"com.apple.mobile.lockdown",
	"com.apple.terminusd",

	// Pure telemetry, analytics, and diagnostic uploaders.
	"com.apple.osanalytics.osanalyticshelper",
	"com.apple.osanalytics.osanalyticshelper.agent",
	"com.apple.analyticsagent",
	"com.apple.audioanalyticsd",
	"com.apple.ecosystemanalyticsd",
	"com.apple.geoanalyticsd",
	"com.apple.inputanalyticsd",
	"com.apple.wifianalyticsd",
	"com.apple.cloudtelemetryd",
	"com.apple.hangtelemetryd",
	"com.apple.libsqlite3.dbtelemetryd",
	"com.apple.usbctelemetryd",
	"com.apple.rtcreportingd",
	"com.apple.diagnosticspushd",
	"com.apple.logd_reporter",
	"com.apple.signpost.signpost_reporter",
	"com.apple.systemstats.microstackshot_periodic",
	"com.apple.nand.aspcarry",
	"com.apple.proactiveeventtrackerd",
	"com.apple.Maps.geocorrectiond",
	"com.apple.ap.adprivacyd",

	// Background Duet / proactive / AI / Fitness+ schedulers that trigger boot storms.
	"com.apple.dasd",
	"com.apple.biomed",
	"com.apple.contextstored",
	"com.apple.coreduetd",
	"com.apple.duetexpertd",
	"com.apple.suggestd",
	"com.apple.siriknowledged",
	"com.apple.modelcatalogd",
	"com.apple.modelmanagerd",
	"com.apple.visualintelligenced",
	"com.apple.spotlightknowledged",
	"com.apple.spotlightknowledged.updater",
	"com.apple.parsecd",
	"com.apple.triald",
	"com.apple.fitcore",
	"com.apple.fitcore.session",
	"com.apple.activityawardsd",
	"com.apple.activitysharingd",

	// HomeKit / Thread.
	"com.apple.homed",
	"com.apple.ThreadCommissionerService",

	// Siri / Speech / AI / MicroLocation / AppIntents.
	"com.apple.assistantd",
	"com.apple.sirittsd",
	"com.apple.corespeechd",
	"com.apple.generativeexperiencesd",
	"com.apple.siriactionsd",
	"com.apple.ospredictiond",
	"com.apple.intelligentroutingd",
	"com.apple.milod",
	"com.apple.linkd",

	// Cellular / Telephony / FaceTime / iMessage / Voicemail.
	"com.apple.CommCenter",
	"com.apple.CommCenterMobileHelper",
	"com.apple.telephonyutilities.callservicesd",
	"com.apple.callverificationd",
	"com.apple.voicemail.vmd",
	"com.apple.identityservicesd",
	"com.apple.imagent",
	"com.apple.transparencyd",
	"com.apple.StatusKitAgent",
	"com.apple.sociallayerd",
	"com.apple.cmfsyncagent",

	// iCloud / Push / Apple ID / Store / TV / Books / GameCenter / Wallet / Finance.
	"com.apple.cloudd",
	"com.apple.apsd",
	"com.apple.syncdefaultsd",
	"com.apple.backupd",
	"com.apple.appleaccountd",
	"com.apple.appleidsetupd",
	"com.apple.akd",
	"com.apple.cdpd",
	"com.apple.ind",
	"com.apple.followupd",
	"com.apple.ndoagent",
	"com.apple.devicecheckd",
	"com.apple.adid",
	"com.apple.amsengagementd",
	"com.apple.amsaccountsd",
	"com.apple.appstored",
	"com.apple.itunesstored",
	"com.apple.bookassetd",
	"com.apple.jetpackassetd",
	"com.apple.watchlistd",
	"com.apple.videosubscriptionsd",
	"com.apple.gamed",
	"com.apple.gamepolicyd",
	"com.apple.passd",
	"com.apple.financed",
	"com.apple.seserviced",
	"com.apple.frauddefensed",

	// Location / Routine / Find My / Maps Push / Health.
	"com.apple.locationd",
	"com.apple.routined",
	"com.apple.Maps.mapspushd",
	"com.apple.findmy.findmylocated",
	"com.apple.icloud.findmydeviced",
	"com.apple.icloud.searchpartyd",
	"com.apple.healthd",

	// Screen Time / Family Controls / MDM / Device Configuration.
	"com.apple.ScreenTimeAgent",
	"com.apple.ScreenTimeSettingsAgent",
	"com.apple.UsageTrackingAgent",
	"com.apple.FamilyControlsAgent",
	"com.apple.ManagedSettingsAgent",
	"com.apple.familycircled",
	"com.apple.askpermissiond",
	"com.apple.dmd",
	"com.apple.deviceconfigurationd",
	"com.apple.DeviceConfigurationAgent",
	"com.apple.appmanagedfeaturesd",

	// Continuity / AirDrop / CarPlay / External Accessories / OTA Assets / Telemetry / Indexers.
	// Note: com.apple.sharingd is moved to opt-in Tier-0.5 launchdMinimalServicesDisabledLabels (#471).
	"com.apple.rapportd",
	"com.apple.cloudpaird",
	"com.apple.coreservices.useractivityd",
	"com.apple.carkitd",
	"com.apple.deviceaccessd",
	"com.apple.bluetoothuserd",
	"com.apple.wifip2pd",
	"com.apple.MobileInternetSharing",
	"com.apple.mobileassetd",
	"com.apple.analyticsd",
	"com.apple.privacyaccountingd",
	"com.apple.batteryintelligenced",
	"com.apple.powerexperienced",
	"com.apple.ctkd",
	"com.apple.remoted",
	"com.apple.centaurid",
	"com.apple.networkserviceproxy",
	"com.apple.symptomsd",
	"com.apple.pfd",
	"com.apple.donotdisturbd",
	"com.apple.liveactivitiesd",
	"com.apple.mediaanalysisd",
	"com.apple.photoanalysisd",

	// Spotlight / Background indexers.
	// Note: com.apple.chronod stays in Tier-0 (#342); AccessibilityUIServer/axassetsd are Tier-0.5 (#88/#117).
	"com.apple.searchd",
	"com.apple.corespotlightservice",
	"com.apple.spotlight.IndexAgent",
	"com.apple.siriappintentsd",
	"com.apple.remoteappintentsd",
	"com.apple.contacts.postersyncd",
	"com.apple.contacts.donation-agent",
	"com.apple.assetsd.nebulad",
}

// Daemons an earlier prune disabled that apps/boot turned out to need: disableDaemons takes
// them out of disabled.plist again on existing roots that have them there.
var launchdReenabledLabels = []string{
	"com.apple.videocodecd",
	"com.apple.nanoregistryd",
	"com.apple.nanoregistrylaunchd",
	"com.apple.chronod",
}

// Non-default system wallpaper and StandBy (Ambient) Poster extensions removed from
// launchd.plist's AppExtensions table so PosterBoard does not spawn a burst of unused
// poster processes during boot. MercuryPosterExtension (active default wallpaper) and
// LegacyPoster/LoadingPoster/NullPoster fallbacks are preserved.
var launchdDisabledAppExtensions = []string{
	"/System/Library/ExtensionKit/Extensions/AmbientPhotoFramePosterProvider.appex",
	"/System/Library/ExtensionKit/Extensions/AvatarPosterExtension.appex",
	"/System/Library/ExtensionKit/Extensions/ClockPosterExtension.appex",
	"/System/Library/ExtensionKit/Extensions/CollectionsPoster.appex",
	"/System/Library/ExtensionKit/Extensions/DynamicBackgroundPosterExtension.appex",
	"/System/Library/ExtensionKit/Extensions/GradientBackgroundPosterExtension.appex",
	"/System/Library/ExtensionKit/Extensions/PhotosPosterProvider.appex",
	"/System/Library/Frameworks/ContactsUI.framework/PlugIns/MonogramPosterExtension.appex",
	"/System/Library/PrivateFrameworks/AmbientUI.framework/PlugIns/InfographPoster.appex",
	"/System/Library/PrivateFrameworks/ClockPoster.framework/PlugIns/ClockPosterExtension.appex",
}

// Tier-0 boot-critical and retry-loop-sensitive system daemons whose launchd.plist
// definitions ALWAYS stay completely untouched across both Standard and Low-RAM profiles.
var launchdCoreKeepLabels = map[string]bool{
	"com.apple.SpringBoard":                    true,
	"com.apple.backboardd":                     true,
	"com.apple.runningboardd":                  true,
	"com.apple.logd":                           true,
	"com.apple.UserEventAgent-System":          true,
	"com.apple.containermanagerd":              true,
	"com.apple.configd":                        true,
	"com.apple.distnoted.xpc.daemon":           true,
	"com.apple.fseventsd":                      true,
	"com.apple.mobile.keybagd":                 true,
	"com.apple.mobile.usermanagerd":            true,
	"com.apple.MobileFileIntegrity":            true,
	"com.apple.powerd":                         true,
	"com.apple.powerexceptionsd":               true,
	"com.apple.timed":                          true,
	"com.apple.syslogd":                        true,
	"com.apple.securityd":                      true,
	"com.apple.tccd":                           true,
	"com.apple.trustd":                         true,
	"com.apple.notifyd":                        true,
	"com.apple.cfprefsd.xpc.daemon.system":     true,
	"com.apple.lsd":                            true,
	"com.apple.mDNSResponder.reloaded":         true,
	"com.apple.audiomxd":                       true,
	"com.apple.iconservices.iconservicesagent": true,
	"com.apple.pluginkit.pkd":                  true,
	"com.apple.fonts.fontservicesd":            true,
	"com.apple.filesystems.apfs_iosd":          true,
	"com.apple.bluetoothd":                     true,
	"com.apple.wifid":                          true,
	"com.apple.WirelessRadioManager":           true,
	"com.apple.PerfPowerServices":              true,
	"com.apple.seld":                           true,
	"com.apple.aonsensed":                      true,
	"com.apple.nanoregistryd":                  true,
	"com.apple.nanoregistrylaunchd":            true,
	"com.apple.chronod":                        true,
	"dev.idroid.installd":                      true,
}

// Non-Tier-0 jobs kept eager in Standard mode, but pruned in 8 GB Low-RAM mode.
var launchdStdOnlyKeepLabels = map[string]bool{
	"com.apple.ClarityBoard":            true,
	"com.apple.checkerboard":            true,
	"com.apple.devicerecoveryassistant": true,
	"com.apple.dhcp6d":                  true,
	"com.apple.sntpd":                   true,
}

// pruneLaunchdCache rewrites /System/Library/xpc/launchd.plist (the firmware's sole job
// cache) from a preserved .orig copy: core daemons stay untouched, disabled daemons are
// removed from LaunchDaemons (so launchd never registers their MachServices or spawns them
// on demand), and all other daemons lose eager RunAtLoad/KeepAlive/LaunchEvents while
// keeping their MachServices intact so they still launch on demand.
func pruneLaunchdCache(root string, lowRam, minimalServices bool) error {
	xpcDir := filepath.Join(root, "System/Library/xpc")
	cachePath := filepath.Join(xpcDir, "launchd.plist")
	origPath := cachePath + ".orig"
	stampPath := filepath.Join(xpcDir, ".launchd.pruned")
	wantStamp := pruneVersionFor(lowRam, minimalServices)

	if _, err := os.Stat(cachePath); os.IsNotExist(err) {
		return nil
	}
	if _, err := os.Stat(origPath); err == nil {
		if b, err := os.ReadFile(stampPath); err == nil && string(b) == wantStamp {
			return nil
		}
	} else if os.IsNotExist(err) {
		origBytes, err := os.ReadFile(cachePath)
		if err != nil {
			return fmt.Errorf("read launchd.plist: %w", err)
		}
		tmp := origPath + ".tmp"
		if err := os.WriteFile(tmp, origBytes, 0o644); err != nil {
			return fmt.Errorf("backup launchd.plist: %w", err)
		}
		if err := os.Rename(tmp, origPath); err != nil {
			os.Remove(tmp)
			return fmt.Errorf("commit launchd.plist.orig: %w", err)
		}
	} else {
		return err
	}

	raw, err := os.ReadFile(origPath)
	if err != nil {
		return fmt.Errorf("read launchd.plist.orig: %w", err)
	}
	var doc map[string]any
	if _, err := plist.Unmarshal(raw, &doc); err != nil {
		return fmt.Errorf("unmarshal launchd.plist: %w", err)
	}

	pruneLaunchdDoc(doc, lowRam, minimalServices)

	out, err := plist.Marshal(doc, plist.BinaryFormat)
	if err != nil {
		return fmt.Errorf("marshal launchd.plist: %w", err)
	}
	tmp := cachePath + ".tmp"
	if err := os.WriteFile(tmp, out, 0o644); err != nil {
		return fmt.Errorf("write launchd.plist: %w", err)
	}
	if err := os.Rename(tmp, cachePath); err != nil {
		os.Remove(tmp)
		return fmt.Errorf("replace launchd.plist: %w", err)
	}
	return os.WriteFile(stampPath, []byte(wantStamp), 0o644)
}

func pruneLaunchdDoc(doc map[string]any, lowRam, minimalServices bool) {
	if lds, ok := doc["LaunchDaemons"].(map[string]any); ok {
		disabled := make(map[string]bool, len(launchdDisabledLabels)+len(launchdLowRamDisabledLabels)+len(launchdMinimalServicesDisabledLabels))
		for _, l := range launchdDisabledLabels {
			disabled[l] = true
		}
		if lowRam {
			for _, l := range launchdLowRamDisabledLabels {
				disabled[l] = true
			}
		}
		if minimalServices {
			for _, l := range launchdMinimalServicesDisabledLabels {
				disabled[l] = true
			}
		}
		for key, rawJob := range lds {
			job, ok := rawJob.(map[string]any)
			if !ok {
				continue
			}
			label, _ := job["Label"].(string)
			// Tier-0 boot-critical jobs are ALWAYS preserved regardless of profile.
			if launchdCoreKeepLabels[label] {
				continue
			}
			if !lowRam && launchdStdOnlyKeepLabels[label] {
				continue
			}
			if disabled[label] {
				delete(lds, key)
				continue
			}
			// Keep MachServices (and all other attributes) so user-facing daemons start on demand.
			delete(job, "RunAtLoad")
			delete(job, "KeepAlive")
			delete(job, "LaunchEvents")
		}
	}
	if appex, ok := doc["AppExtensions"].(map[string]any); ok {
		for _, key := range launchdDisabledAppExtensions {
			delete(appex, key)
		}
	}
}

// iDroid's own daemons, which launchd takes from the job cache like the firmware's: the app
// installer (guest/installer; the app puts its program into the root at every boot).
const installerJobKey = "/System/Library/LaunchDaemons/dev.idroid.installd.plist"

func installerJob() map[string]any {
	return map[string]any{
		"Label":            "dev.idroid.installd",
		"ProgramArguments": []any{"/usr/libexec/idroid-installd"},
		"UserName":         "root",
		"RunAtLoad":        true,
		"KeepAlive":        true,
		"ProcessType":      "Background",
	}
}

// ensureOwnJobs puts iDroid's daemons into /System/Library/xpc/launchd.plist where they are
// missing or differ (`fwprep data`, and `fwprep job`, which the app runs before a boot when
// the cache lacks them: pruneLaunchdCache makes the cache again from the firmware's).
func ensureOwnJobs(root string) error {
	cachePath := filepath.Join(root, "System/Library/xpc/launchd.plist")
	raw, err := os.ReadFile(cachePath)
	if os.IsNotExist(err) {
		return nil
	}
	if err != nil {
		return fmt.Errorf("read launchd.plist: %w", err)
	}
	var doc map[string]any
	if _, err := plist.Unmarshal(raw, &doc); err != nil {
		return fmt.Errorf("unmarshal launchd.plist: %w", err)
	}
	lds, ok := doc["LaunchDaemons"].(map[string]any)
	if !ok {
		return fmt.Errorf("launchd.plist has no LaunchDaemons")
	}
	want := installerJob()
	if reflect.DeepEqual(lds[installerJobKey], want) {
		return nil
	}
	lds[installerJobKey] = want
	out, err := plist.Marshal(doc, plist.BinaryFormat)
	if err != nil {
		return fmt.Errorf("marshal launchd.plist: %w", err)
	}
	tmp := cachePath + ".tmp"
	if err := os.WriteFile(tmp, out, 0o644); err != nil {
		return fmt.Errorf("write launchd.plist: %w", err)
	}
	if err := os.Rename(tmp, cachePath); err != nil {
		os.Remove(tmp)
		return fmt.Errorf("replace launchd.plist: %w", err)
	}
	return nil
}

func jobCmd(args []string) error {
	fl := flag.NewFlagSet("job", flag.ExitOnError)
	root := fl.String("root", "", "the root")
	lowRam := fl.Bool("low-ram", false, "apply 8 GB Low-RAM daemon pruning profile")
	minimalServices := fl.Bool("minimal-services", false, "opt-in Tier-0.5 prune (disables AssistiveTouch & Share Sheet for extra RAM)")
	applyProfile := fl.Bool("apply-profile", false, "re-prune launchd.plist from .orig for current low-ram / minimal-services settings")
	fl.Parse(args)
	if *root == "" || fl.NArg() != 0 {
		usage()
	}
	if *applyProfile || *lowRam || *minimalServices {
		if err := pruneLaunchdCache(*root, *lowRam, *minimalServices); err != nil {
			return err
		}
		if err := disableDaemons(filepath.Join(*root, "private/var/db/com.apple.xpc.launchd"), *lowRam, *minimalServices); err != nil {
			return err
		}
	}
	return ensureOwnJobs(*root)
}
