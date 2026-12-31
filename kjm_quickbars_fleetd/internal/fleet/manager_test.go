package fleet

import (
	"crypto/sha256"
	"encoding/hex"
	"io"
	"log/slog"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/keenanjmoore/QuickBars/kjm_quickbars_fleetd/internal/ha"
)

func TestSelectAppApkAsset(t *testing.T) {
	assets := []GitHubAsset{
		{Name: "shieldlocator-release.apk", BrowserDownloadURL: "https://example.com/sl.apk"},
		{Name: "shieldlocator-release.apk.sha256", BrowserDownloadURL: "https://example.com/sl.sha256"},
		{Name: "app-release.apk", BrowserDownloadURL: "https://example.com/app.apk"},
		{Name: "app-release.apk.sha256", BrowserDownloadURL: "https://example.com/app.sha256"},
		{Name: "kjm-quickbars-fleetd-linux-arm64", BrowserDownloadURL: "https://example.com/fleetd"},
	}

	apk, sha, err := SelectAppApkAsset(assets)
	if err != nil {
		t.Fatalf("SelectAppApkAsset failed: %v", err)
	}
	if apk.Name != "app-release.apk" {
		t.Fatalf("got apk %q, want app-release.apk", apk.Name)
	}
	if sha == nil || sha.Name != "app-release.apk.sha256" {
		t.Fatalf("got sha %+v, want app-release.apk.sha256", sha)
	}
}

func TestBuildSleepSafeRebindCmd(t *testing.T) {
	safe := BuildSleepSafeRebindCmd(DefaultA11yComponent, false)
	for _, want := range []string{
		"mWakefulness=",
		"pidof dev.trooped.tvquickbars",
		"--include-stopped-packages",
		"SKIP_ASLEEP",
		"com.plexapp.android",
		"DEFER_PLEX",
		"dev.trooped.tvquickbars/dev.trooped.tvquickbars.services.QuickBarService",
		"dev.trooped.tvquickbars/*",
		"com.spocky.projengmenu/com.spocky.projengmenu.services.ProjectivyAccessibilityService",
		"settings put secure accessibility_enabled 1",
	} {
		if !strings.Contains(safe, want) {
			t.Fatalf("expected %q in sleep-safe rebind cmd: %s", want, safe)
		}
	}

	forced := BuildSleepSafeRebindCmd(DefaultA11yComponent, true)
	if strings.Contains(forced, "SKIP_ASLEEP") || strings.Contains(forced, "DEFER_PLEX") {
		t.Fatalf("forced rebind cmd should omit sleep/plex guards: %s", forced)
	}
}

func TestBuildApkPullAndInstallCmds(t *testing.T) {
	pull := BuildApkPullCmd("192.168.1.146", 18190, "deadbeef")
	for _, want := range []string{
		`if [ "$got" != "deadbeef" ]`,
		"(sleep 4) | /system/bin/nc -w 10 192.168.1.146 18190 > /data/local/tmp/q.apk",
		"/system/bin/sha256sum /data/local/tmp/q.apk",
		"SHA_OK:",
	} {
		if !strings.Contains(pull, want) {
			t.Fatalf("missing %q in pull cmd: %s", want, pull)
		}
	}

	inst := BuildApkInstallCmd(DefaultProvisionComp, DefaultProvisionAct)
	for _, want := range []string{
		"pm install -r -f /data/local/tmp/q.apk",
		"am broadcast --include-stopped-packages -a dev.trooped.tvquickbars.ADB_PROVISION -n dev.trooped.tvquickbars/.receivers.AdbProvisionReceiver --ez persistent true",
	} {
		if !strings.Contains(inst, want) {
			t.Fatalf("missing %q in install cmd: %s", want, inst)
		}
	}
}

func TestBuildLocatorCmd(t *testing.T) {
	if got := BuildLocatorCmd("shield", "start", ""); got != "am start -n com.nvidia.remotelocator/.ShieldRemoteLocatorActivity" {
		t.Fatalf("unexpected shield start cmd: %s", got)
	}
	if got := BuildLocatorCmd("shield", "stop", ""); got != "am broadcast -a com.nvidia.action.LOCATE_ACCESSORIES_STOP -n com.nvidia.blakepairing/.receivers.LocatorReceiver" {
		t.Fatalf("unexpected shield stop cmd: %s", got)
	}
	if got := BuildLocatorCmd("sabrina", "stop", "AA:BB:CC"); !strings.Contains(got, DefaultLocatorComp+" --es mode stop --es mac AA:BB:CC") {
		t.Fatalf("unexpected sabrina stop cmd: %s", got)
	}
	ramCmd := BuildShieldRamOptimizeCmd()
	if !strings.Contains(ramCmd, "always_finish_activities 0") ||
		!strings.Contains(ramCmd, "device_config put activity_manager max_cached_processes 1") ||
		!strings.Contains(ramCmd, "max_cached_processes=1") {
		t.Fatalf("unexpected ram optimize cmd: %s", ramCmd)
	}
}

func TestServeOneRelayConnCleanEOF(t *testing.T) {
	tmp := filepath.Join(t.TempDir(), "app-release.apk")
	payload := make([]byte, 256*1024+777)
	for i := range payload {
		payload[i] = byte(i * 31)
	}
	if err := os.WriteFile(tmp, payload, 0o644); err != nil {
		t.Fatal(err)
	}
	wantSum := sha256.Sum256(payload)
	wantHex := hex.EncodeToString(wantSum[:])

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()

	go func() {
		conn, err := ln.Accept()
		if err != nil {
			return
		}
		serveOneRelayConn(conn, tmp, slog.Default())
	}()

	c, err := net.Dial("tcp", ln.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()

	got, err := io.ReadAll(c)
	if err != nil {
		t.Fatalf("ReadAll failed: %v", err)
	}
	gotSum := sha256.Sum256(got)
	gotHex := hex.EncodeToString(gotSum[:])
	if gotHex != wantHex {
		t.Fatalf("relay mismatch: got len=%d sha=%s, want len=%d sha=%s", len(got), gotHex, len(payload), wantHex)
	}
}

func TestResolveDevices(t *testing.T) {
	m := NewManager(nil, Config{}, nil, nil, nil)
	all, err := m.ResolveDevices("all")
	if err != nil || len(all) != 4 {
		t.Fatalf("expected 4 default devices, got %d (%v)", len(all), err)
	}
	living, err := m.ResolveDevices("PAWN0F35")
	if err != nil || len(living) != 1 || living[0].Host != "192.168.1.102" {
		t.Fatalf("unexpected PAWN0F35 match: %+v (%v)", living, err)
	}
}

func TestExitedPlexTransition(t *testing.T) {
	m := NewManager(nil, Config{}, nil, nil, nil)
	devs, err := m.ResolveDevices("3NNZ59AM")
	if err != nil || len(devs) != 1 {
		t.Fatalf("expected 3NNZ59AM device: %+v (%v)", devs, err)
	}
	dev := devs[0]
	oldSt := &ha.State{
		EntityID:   dev.ADBMediaPlayer,
		State:      "playing",
		Attributes: map[string]any{"app_id": "com.plexapp.android", "app_name": "Plex"},
	}
	newSt := &ha.State{
		EntityID:   dev.ADBMediaPlayer,
		State:      "idle",
		Attributes: map[string]any{"app_id": "com.spocky.projengmenu", "app_name": "Projectivy"},
	}
	if !m.exitedPlexTransitionLocked(dev, dev.ADBMediaPlayer, oldSt, newSt) {
		t.Fatal("expected exitedPlexTransitionLocked=true when exiting Plex playback")
	}
	if m.exitedPlexTransitionLocked(dev, dev.ADBMediaPlayer, oldSt, oldSt) {
		t.Fatal("expected exitedPlexTransitionLocked=false when Plex remains playing")
	}
}
