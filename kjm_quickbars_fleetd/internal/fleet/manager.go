package fleet

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/keenanjmoore/QuickBars/kjm_quickbars_fleetd/internal/adb"
	"github.com/keenanjmoore/QuickBars/kjm_quickbars_fleetd/internal/ha"
	"github.com/keenanjmoore/QuickBars/kjm_quickbars_fleetd/internal/mdns"
)

const (
	DefaultPackageName   = "dev.trooped.tvquickbars"
	DefaultA11yComponent = "dev.trooped.tvquickbars/dev.trooped.tvquickbars.services.QuickBarService"
	DefaultProvisionComp = "dev.trooped.tvquickbars/.receivers.AdbProvisionReceiver"
	DefaultProvisionAct  = "dev.trooped.tvquickbars.ADB_PROVISION"
	DefaultLocatorComp   = "dev.antigravity.shieldlocator/.LocateActivity"
	DefaultGitHubRepo    = "keenanjmoore/QuickBars"
	DefaultRelayPort     = 18190
)

// DeviceConfig defines one managed Android TV / NVIDIA SHIELD device in the fleet.
type DeviceConfig struct {
	ID             string `json:"id"`
	Name           string `json:"name"`
	AppID          string `json:"app_id"`
	Host           string `json:"host"`
	DeviceType     string `json:"device_type"` // "shield" or "sabrina"
	SensorEntity   string `json:"sensor_entity"`
	ADBMediaPlayer string `json:"adb_media_player"`
	RemoteEntity   string `json:"remote_entity"`
	ConfigEntryID  string `json:"config_entry_id"`
	LocatorMAC     string `json:"locator_mac,omitempty"`
}

// Config configures the fleet Manager.
type Config struct {
	GitHubRepo       string
	AdvertiseHost    string
	RelayPort        int
	CacheDir         string
	A11yComponent    string
	PreserveServices []string
	Devices          []DeviceConfig
}

// DefaultDevices returns the preconfigured 4-TV fleet on Keenan's LAN.
func DefaultDevices() []DeviceConfig {
	return []DeviceConfig{
		{
			ID:             "living_room_shield",
			Name:           "Living Room Shield",
			AppID:          "PAWN0F35",
			Host:           "192.168.1.102",
			DeviceType:     "shield",
			SensorEntity:   "sensor.quickbars_living_room_shield",
			ADBMediaPlayer: "media_player.living_room_shield_adb",
			ConfigEntryID:  "48d4c5b82bde8df83ba2829d5d029c7d",
		},
		{
			ID:             "dining_room_shield",
			Name:           "Dining Room Shield",
			AppID:          "3NNZ59AM",
			Host:           "192.168.1.103",
			DeviceType:     "shield",
			SensorEntity:   "sensor.quickbars_dining_room_shield",
			ADBMediaPlayer: "media_player.dining_room_shield_adb",
			ConfigEntryID:  "61ce471324536d1390b431f3a351c4cc",
		},
		{
			ID:             "conners_shield",
			Name:           "Conners Shield",
			AppID:          "C4C9M9WK",
			Host:           "192.168.1.105",
			DeviceType:     "shield",
			SensorEntity:   "sensor.quickbars_conners_shield",
			ADBMediaPlayer: "media_player.conners_shield_adb",
			ConfigEntryID:  "01JG78VXPN4GMK8P4S0658PFJK",
		},
		{
			ID:             "sabrinas_google_tv",
			Name:           "Sabrinas Google TV",
			AppID:          "SABRTV01",
			Host:           "192.168.1.104",
			DeviceType:     "sabrina",
			SensorEntity:   "sensor.quickbars_sabrinas_google_tv",
			ADBMediaPlayer: "media_player.sabrina_s_room_google_tv",
			RemoteEntity:   "remote.master_bedroom_google_tv",
			ConfigEntryID:  "01JK783SH066HXG1TFT0JDA1N2",
		},
	}
}

// DeviceStatus merges static device config with live Home Assistant sensor/ADB state.
type DeviceStatus struct {
	DeviceConfig
	SensorState    string `json:"sensor_state"`
	Version        string `json:"version"`
	VersionCode    int    `json:"version_code"`
	DisplayOn      *bool  `json:"display_on,omitempty"`
	A11yBound      *bool  `json:"a11y_bound,omitempty"`
	ForegroundApp  string `json:"foreground_app,omitempty"`
	ADBState       string `json:"adb_state"`
	RemoteState    string `json:"remote_state,omitempty"`
	PendingRebind  bool   `json:"pending_rebind"`
	LastAction     string `json:"last_action,omitempty"`
	LastActionAt   string `json:"last_action_at,omitempty"`
	LastSawOnline  string `json:"last_saw_online,omitempty"`
	ActivePlexPlay bool   `json:"active_plex_play"`
}

// ActionResult reports the outcome of an operation against one TV.
type ActionResult struct {
	DeviceID  string `json:"device_id"`
	Host      string `json:"host"`
	Transport string `json:"transport,omitempty"` // "ha_adb", "direct_tcp", "mdns_tls", "ha_remote", "skipped"
	OK        bool   `json:"ok"`
	Status    string `json:"status"`
	Output    string `json:"output,omitempty"`
	Error     string `json:"error,omitempty"`
}

// RolloutRequest configures an APK fleet rollout.
type RolloutRequest struct {
	Target          string `json:"target"` // "all" or device id/app_id/ip/name
	Tag             string `json:"tag"`    // e.g. "v1.8.8" or "latest"
	AllowUIFallback bool   `json:"allow_ui_fallback"`
	Force           bool   `json:"force"`
}

// CachedAPK holds metadata for the currently downloaded GitHub APK asset.
type CachedAPK struct {
	Tag       string `json:"tag"`
	AssetName string `json:"asset_name"`
	LocalPath string `json:"local_path"`
	SHA256    string `json:"sha256"`
	Size      int64  `json:"size"`
	FetchedAt string `json:"fetched_at"`
}

// GitHubAsset represents an asset object returned by the GitHub Releases API.
type GitHubAsset struct {
	Name               string `json:"name"`
	BrowserDownloadURL string `json:"browser_download_url"`
	Size               int64  `json:"size"`
}

// Manager orchestrates HA-first + Go-ADB fleet monitoring, locator, A11y self-healing, and OTA rollout.
type Manager struct {
	cfg        Config
	ha         *ha.Client
	signer     *adb.Signer
	httpClient *http.Client
	logger     *slog.Logger

	mu             sync.RWMutex
	states         map[string]*ha.State
	pendingRebind  map[string]bool
	lastRebindAt   map[string]time.Time
	lastAction     map[string]string
	lastActionAt   map[string]time.Time
	debounceTimers map[string]*time.Timer
	cachedAPK      *CachedAPK
	relayActive    bool
	rolloutMu      sync.Mutex
	stateObserver  func(entityID, newState, oldState string)
	rootCtx        context.Context
}

// NewManager creates a fleet Manager.
func NewManager(ctx context.Context, cfg Config, haClient *ha.Client, signer *adb.Signer, logger *slog.Logger) *Manager {
	if cfg.GitHubRepo == "" {
		cfg.GitHubRepo = DefaultGitHubRepo
	}
	if cfg.RelayPort <= 0 {
		cfg.RelayPort = DefaultRelayPort
	}
	if cfg.CacheDir == "" {
		cfg.CacheDir = "/tmp/kjm_quickbars_fleetd"
	}
	if cfg.A11yComponent == "" {
		cfg.A11yComponent = DefaultA11yComponent
	}
	if len(cfg.Devices) == 0 {
		cfg.Devices = DefaultDevices()
	}
	if logger == nil {
		logger = slog.Default()
	}
	if ctx == nil {
		ctx = context.Background()
	}

	return &Manager{
		cfg:            cfg,
		ha:             haClient,
		signer:         signer,
		httpClient:     &http.Client{Timeout: 60 * time.Second},
		logger:         logger,
		states:         make(map[string]*ha.State),
		pendingRebind:  make(map[string]bool),
		lastRebindAt:   make(map[string]time.Time),
		lastAction:     make(map[string]string),
		lastActionAt:   make(map[string]time.Time),
		debounceTimers: make(map[string]*time.Timer),
		rootCtx:        ctx,
	}
}

// SetStateObserver registers an optional hook invoked on HA state_changed updates.
func (m *Manager) SetStateObserver(fn func(entityID, newState, oldState string)) {
	m.mu.Lock()
	m.stateObserver = fn
	m.mu.Unlock()
}

// AnyTVAwake returns true when at least one configured TV reports display_on=true
// (or before initial state sync populates device sensors).
func (m *Manager) AnyTVAwake() bool {
	m.mu.RLock()
	defer m.mu.RUnlock()
	sawSensor := false
	for _, dev := range m.cfg.Devices {
		st := m.states[dev.SensorEntity]
		if st == nil {
			continue
		}
		sawSensor = true
		if disp, ok := boolAttr(st.Attributes, "display_on"); ok && disp {
			return true
		}
	}
	return !sawSensor
}

// SyncStates refreshes cached Home Assistant states once.
func (m *Manager) SyncStates(ctx context.Context) error {
	if m.ha == nil {
		return errors.New("ha client is nil")
	}
	all, err := m.ha.GetStates(ctx)
	if err != nil {
		return err
	}
	m.mu.Lock()
	for i := range all {
		st := all[i]
		if st.EntityID != "" {
			stCopy := st
			m.states[st.EntityID] = &stCopy
		}
	}
	m.mu.Unlock()
	return nil
}

// OnStateChanged processes Home Assistant WebSocket state_changed events for fleet self-healing.
func (m *Manager) OnStateChanged(entityID string, newState, oldState *ha.State) {
	if entityID == "" || newState == nil {
		return
	}

	m.mu.Lock()
	stCopy := *newState
	m.states[entityID] = &stCopy

	var triggerDev *DeviceConfig
	obs := m.stateObserver
	for i := range m.cfg.Devices {
		dev := m.cfg.Devices[i]
		if entityID != dev.SensorEntity && entityID != dev.ADBMediaPlayer {
			continue
		}
		if m.pendingRebind[dev.ID] && !m.isDevicePlayingPlexLocked(dev) && m.exitedPlexTransitionLocked(dev, entityID, oldState, newState) {
			m.lastRebindAt[dev.ID] = time.Time{}
		}
		if !m.shouldAutoRebindLocked(dev, oldState, newState) {
			continue
		}
		last := m.lastRebindAt[dev.ID]
		if time.Since(last) < 90*time.Second {
			continue
		}
		d := dev
		triggerDev = &d
		if oldTimer, exists := m.debounceTimers[dev.ID]; exists {
			oldTimer.Stop()
		}
		m.debounceTimers[dev.ID] = time.AfterFunc(4*time.Second, func() {
			ctx, cancel := context.WithTimeout(m.rootCtx, 35*time.Second)
			defer cancel()
			res := m.rebindDevice(ctx, *triggerDev, false)
			m.logger.Info("auto post-playback/wake rebind completed",
				"device", triggerDev.ID, "ok", res.OK, "status", res.Status, "transport", res.Transport)
		})
	}
	m.mu.Unlock()

	if obs != nil {
		oldStr := ""
		if oldState != nil {
			oldStr = oldState.State
		}
		obs(entityID, newState.State, oldStr)
	}
}

func (m *Manager) exitedPlexTransitionLocked(dev DeviceConfig, entityID string, oldState, newState *ha.State) bool {
	if oldState == nil || newState == nil {
		return false
	}
	if entityID == dev.SensorEntity {
		oldFg := strings.ToLower(stringAttr(oldState.Attributes, "foreground_app"))
		newFg := strings.ToLower(stringAttr(newState.Attributes, "foreground_app"))
		return strings.Contains(oldFg, "plex") && !strings.Contains(newFg, "plex")
	}
	if entityID == dev.ADBMediaPlayer {
		oldApp := strings.ToLower(stringAttr(oldState.Attributes, "app_id") + " " + stringAttr(oldState.Attributes, "app_name"))
		newApp := strings.ToLower(stringAttr(newState.Attributes, "app_id") + " " + stringAttr(newState.Attributes, "app_name"))
		return (strings.EqualFold(oldState.State, "playing") && !strings.EqualFold(newState.State, "playing") && strings.Contains(oldApp, "plex")) ||
			(strings.Contains(oldApp, "plex") && !strings.Contains(newApp, "plex"))
	}
	return false
}

func (m *Manager) shouldAutoRebindLocked(dev DeviceConfig, oldState, newState *ha.State) bool {
	sensor := m.states[dev.SensorEntity]
	if sensor == nil || sensor.State != "online" {
		return false
	}
	dispOn, hasDisp := boolAttr(sensor.Attributes, "display_on")
	a11yBound, hasA11y := boolAttr(sensor.Attributes, "a11y_bound")
	if !hasDisp || !dispOn || !hasA11y || a11yBound {
		return false
	}
	if m.isDevicePlayingPlexLocked(dev) {
		return false
	}

	// Only trigger automatically if either a previous Plex defer queued pendingRebind,
	// display just turned on from off, a11y dropped while awake, or ADB player exited Plex.
	if m.pendingRebind[dev.ID] {
		return true
	}
	if newState.EntityID == dev.SensorEntity && oldState != nil {
		oldDisp, _ := boolAttr(oldState.Attributes, "display_on")
		oldA11y, _ := boolAttr(oldState.Attributes, "a11y_bound")
		if (!oldDisp && dispOn) || (oldA11y && !a11yBound) {
			return true
		}
	}
	if newState.EntityID == dev.ADBMediaPlayer && oldState != nil {
		oldApp := stringAttr(oldState.Attributes, "app_id")
		newApp := stringAttr(newState.Attributes, "app_id")
		if strings.Contains(strings.ToLower(oldApp), "plex") &&
			(!strings.Contains(strings.ToLower(newApp), "plex") || newState.State != "playing") {
			return true
		}
	}
	return false
}

// OnFleetEvent handles custom Home Assistant bus events (quickbars.fleet.*).
func (m *Manager) OnFleetEvent(eventType string, data map[string]any) {
	target := stringVal(data, "target")
	if target == "" {
		target = stringVal(data, "device")
	}
	if target == "" {
		target = "all"
	}

	go func() {
		switch eventType {
		case "quickbars.fleet.rebind":
			ctx, cancel := context.WithTimeout(m.rootCtx, 60*time.Second)
			defer cancel()
			_, _ = m.Rebind(ctx, target, boolVal(data, "force"))
		case "quickbars.fleet.restore_adb":
			ctx, cancel := context.WithTimeout(m.rootCtx, 60*time.Second)
			defer cancel()
			_, _ = m.RestoreADB(ctx, target)
		case "quickbars.fleet.locator":
			ctx, cancel := context.WithTimeout(m.rootCtx, 45*time.Second)
			defer cancel()
			mode := stringVal(data, "mode")
			if mode == "" {
				mode = "start"
			}
			_, _ = m.Locate(ctx, target, mode, stringVal(data, "mac"))
		case "quickbars.fleet.rollout":
			ctx, cancel := context.WithTimeout(m.rootCtx, 6*time.Minute)
			defer cancel()
			tag := stringVal(data, "tag")
			if tag == "" {
				tag = "latest"
			}
			_, _ = m.Rollout(ctx, RolloutRequest{
				Target:          target,
				Tag:             tag,
				AllowUIFallback: boolVal(data, "allow_ui_fallback"),
				Force:           boolVal(data, "force"),
			})
		}
	}()
}

// SnapshotStatus returns merged fleet status and cached APK metadata.
func (m *Manager) SnapshotStatus() ([]DeviceStatus, *CachedAPK) {
	m.mu.RLock()
	defer m.mu.RUnlock()

	out := make([]DeviceStatus, 0, len(m.cfg.Devices))
	for _, dev := range m.cfg.Devices {
		ds := DeviceStatus{
			DeviceConfig:   dev,
			SensorState:    "unknown",
			ADBState:       "unknown",
			PendingRebind:  m.pendingRebind[dev.ID],
			LastAction:     m.lastAction[dev.ID],
			ActivePlexPlay: m.isDevicePlayingPlexLocked(dev),
		}
		if t, ok := m.lastActionAt[dev.ID]; ok && !t.IsZero() {
			ds.LastActionAt = t.Format(time.RFC3339)
		}
		if st := m.states[dev.SensorEntity]; st != nil {
			ds.SensorState = st.State
			ds.Version = stringAttr(st.Attributes, "version")
			ds.VersionCode = intAttr(st.Attributes, "version_code")
			ds.ForegroundApp = stringAttr(st.Attributes, "foreground_app")
			ds.LastSawOnline = stringAttr(st.Attributes, "last_seen")
			if d, ok := boolAttr(st.Attributes, "display_on"); ok {
				dc := d
				ds.DisplayOn = &dc
			}
			if a, ok := boolAttr(st.Attributes, "a11y_bound"); ok {
				ac := a
				ds.A11yBound = &ac
			}
		}
		if adbSt := m.states[dev.ADBMediaPlayer]; adbSt != nil {
			ds.ADBState = adbSt.State
			if ds.ForegroundApp == "" {
				ds.ForegroundApp = stringAttr(adbSt.Attributes, "app_id")
			}
		}
		if dev.RemoteEntity != "" {
			if remSt := m.states[dev.RemoteEntity]; remSt != nil {
				ds.RemoteState = remSt.State
			}
		}
		out = append(out, ds)
	}

	var apkCopy *CachedAPK
	if m.cachedAPK != nil {
		cp := *m.cachedAPK
		apkCopy = &cp
	}
	return out, apkCopy
}

// GetCachedAPK returns metadata for the currently downloaded APK if available on disk.
func (m *Manager) GetCachedAPK() *CachedAPK {
	m.mu.RLock()
	defer m.mu.RUnlock()
	if m.cachedAPK == nil {
		return nil
	}
	if _, err := os.Stat(m.cachedAPK.LocalPath); err != nil {
		return nil
	}
	cp := *m.cachedAPK
	return &cp
}

// ResolveDevices matches a target token ("all", device id, app_id, IP, entity_id, or substring).
func (m *Manager) ResolveDevices(target string) ([]DeviceConfig, error) {
	t := strings.ToLower(strings.TrimSpace(target))
	if t == "" || t == "all" {
		out := make([]DeviceConfig, len(m.cfg.Devices))
		copy(out, m.cfg.Devices)
		return out, nil
	}

	var exact []DeviceConfig
	var fuzzy []DeviceConfig
	for _, dev := range m.cfg.Devices {
		candidates := []string{
			dev.ID,
			dev.AppID,
			dev.Host,
			dev.SensorEntity,
			dev.ADBMediaPlayer,
			dev.RemoteEntity,
			dev.Name,
		}
		matchedExact := false
		matchedFuzzy := false
		for _, c := range candidates {
			lc := strings.ToLower(strings.TrimSpace(c))
			if lc == "" {
				continue
			}
			if lc == t {
				matchedExact = true
				break
			}
			if strings.Contains(lc, t) {
				matchedFuzzy = true
			}
		}
		if matchedExact {
			exact = append(exact, dev)
		} else if matchedFuzzy {
			fuzzy = append(fuzzy, dev)
		}
	}
	if len(exact) > 0 {
		return exact, nil
	}
	if len(fuzzy) > 0 {
		return fuzzy, nil
	}
	return nil, fmt.Errorf("unknown target device %q", target)
}

// Rebind performs sleep-safe + Plex-safe accessibility service recovery on matched devices.
func (m *Manager) Rebind(ctx context.Context, target string, force bool) ([]ActionResult, error) {
	devs, err := m.ResolveDevices(target)
	if err != nil {
		return nil, err
	}
	results := make([]ActionResult, 0, len(devs))
	for _, dev := range devs {
		results = append(results, m.rebindDevice(ctx, dev, force))
	}
	return results, nil
}

func (m *Manager) rebindDevice(ctx context.Context, dev DeviceConfig, force bool) ActionResult {
	res := ActionResult{DeviceID: dev.ID, Host: dev.Host}

	// Fast pre-flight from HA state cache unless forced.
	_ = m.refreshDeviceStates(ctx, dev)
	m.mu.RLock()
	sensor := m.states[dev.SensorEntity]
	playingPlex := m.isDevicePlayingPlexLocked(dev)
	m.mu.RUnlock()

	if !force && sensor != nil && sensor.State == "online" {
		if dispOn, ok := boolAttr(sensor.Attributes, "display_on"); ok && !dispOn {
			m.recordAction(dev.ID, "rebind skipped: tv asleep")
			res.OK = true
			res.Transport = "skipped"
			res.Status = "skipped_asleep"
			return res
		}
		if playingPlex {
			m.mu.Lock()
			m.pendingRebind[dev.ID] = true
			m.mu.Unlock()
			m.recordAction(dev.ID, "rebind deferred: plex active")
			res.OK = true
			res.Transport = "skipped"
			res.Status = "deferred_plex"
			return res
		}
	}

	cmd := BuildSleepSafeRebindCmd(m.cfg.A11yComponent, force)
	out, transport, err := m.runADB(ctx, dev, cmd, false)
	res.Transport = transport
	res.Output = out
	if err != nil {
		res.Error = err.Error()
		res.Status = "adb_error"
		m.recordAction(dev.ID, "rebind error: "+err.Error())
		return res
	}

	switch {
	case strings.Contains(out, "SKIP_ASLEEP"):
		m.mu.Lock()
		m.lastRebindAt[dev.ID] = time.Now()
		m.mu.Unlock()
		res.OK = true
		res.Status = "skipped_asleep"
		m.recordAction(dev.ID, "rebind skipped on-device: asleep")
	case strings.Contains(out, "DEFER_PLEX"):
		m.mu.Lock()
		m.pendingRebind[dev.ID] = true
		m.lastRebindAt[dev.ID] = time.Now()
		m.mu.Unlock()
		res.OK = true
		res.Status = "deferred_plex"
		m.recordAction(dev.ID, "rebind deferred on-device: plex active")
	default:
		if strings.EqualFold(dev.DeviceType, "shield") {
			_, _, _ = m.runADB(ctx, dev, BuildShieldRamOptimizeCmd(), false)
		}
		m.mu.Lock()
		m.pendingRebind[dev.ID] = false
		m.lastRebindAt[dev.ID] = time.Now()
		m.mu.Unlock()
		res.OK = true
		res.Status = "rebound"
		m.recordAction(dev.ID, "rebound via "+transport)
	}
	return res
}

// OptimizeRAM applies persistent single-app background process limits on NVIDIA SHIELD devices
// (`always_finish_activities 0`, `activity_manager_constants max_cached_processes=1`) safely over ADB.
func (m *Manager) OptimizeRAM(ctx context.Context, target string) ([]ActionResult, error) {
	devs, err := m.ResolveDevices(target)
	if err != nil {
		return nil, err
	}
	results := make([]ActionResult, 0, len(devs))
	cmd := BuildShieldRamOptimizeCmd()
	for _, dev := range devs {
		res := ActionResult{DeviceID: dev.ID, Host: dev.Host}
		if !strings.EqualFold(dev.DeviceType, "shield") {
			res.OK = true
			res.Transport = "skipped"
			res.Status = "skipped_non_shield"
			results = append(results, res)
			continue
		}
		out, transport, err := m.runADB(ctx, dev, cmd, false)
		res.Transport = transport
		res.Output = out
		if err != nil {
			res.Error = err.Error()
			res.Status = "adb_error"
			m.recordAction(dev.ID, "optimize_ram error: "+err.Error())
		} else {
			res.OK = true
			res.Status = "ram_optimized"
			m.recordAction(dev.ID, "optimize_ram via "+transport)
		}
		results = append(results, res)
	}
	return results, nil
}

// Locate triggers or silences Shield Remote Locator on matching device(s).
func (m *Manager) Locate(ctx context.Context, target, mode, mac string) ([]ActionResult, error) {
	if target == "" || strings.EqualFold(target, "all") {
		// Default to Shield devices when target is unspecified, or all matching target.
		if target == "" {
			target = "living_room_shield"
		}
	}
	devs, err := m.ResolveDevices(target)
	if err != nil {
		return nil, err
	}

	cleanMode := strings.ToLower(strings.TrimSpace(mode))
	switch cleanMode {
	case "", "beep", "alarm", "locate":
		cleanMode = "start"
	case "stop", "status":
	default:
		return nil, fmt.Errorf("unsupported locator mode %q", mode)
	}

	results := make([]ActionResult, 0, len(devs))
	for _, dev := range devs {
		res := ActionResult{DeviceID: dev.ID, Host: dev.Host}
		if cleanMode == "status" {
			out, transport, err := m.runADB(ctx, dev, BuildLocatorStatusCmd(), false)
			res.Transport = transport
			res.Output = out
			if err != nil {
				res.Error = err.Error()
				res.Status = "error"
			} else {
				res.OK = true
				res.Status = "status_ok"
			}
			results = append(results, res)
			continue
		}

		useMAC := strings.TrimSpace(mac)
		if useMAC == "" {
			useMAC = dev.LocatorMAC
		}
		cmd := BuildLocatorCmd(dev.DeviceType, cleanMode, useMAC)
		out, transport, err := m.runADB(ctx, dev, cmd, false)
		res.Transport = transport
		res.Output = out
		if err != nil {
			res.Error = err.Error()
			res.Status = "error"
			m.recordAction(dev.ID, "locator error: "+err.Error())
		} else {
			res.OK = true
			res.Status = "locator_" + cleanMode
			m.recordAction(dev.ID, "locator "+cleanMode+" via "+transport)
		}
		results = append(results, res)
	}
	return results, nil
}

// RestoreADB checks ADB health, uses mDNS TLS->tcpip:5555 when :5555 is closed, and reloads HA androidtv config entry.
func (m *Manager) RestoreADB(ctx context.Context, target string) ([]ActionResult, error) {
	devs, err := m.ResolveDevices(target)
	if err != nil {
		return nil, err
	}
	results := make([]ActionResult, 0, len(devs))
	for _, dev := range devs {
		res := ActionResult{DeviceID: dev.ID, Host: dev.Host}
		out, transport, err := m.runADB(ctx, dev, "echo ADB_OK", true)
		res.Transport = transport
		res.Output = out
		if err != nil {
			res.Error = err.Error()
			res.Status = "adb_unreachable"
			m.recordAction(dev.ID, "restore_adb failed: "+err.Error())
			results = append(results, res)
			continue
		}
		if dev.ConfigEntryID != "" && m.ha != nil && transport != "ha_adb" {
			_ = m.ha.CallService(ctx, "homeassistant", "reload_config_entry", map[string]any{
				"entry_id": dev.ConfigEntryID,
			})
		}
		res.OK = true
		res.Status = "adb_restored"
		m.recordAction(dev.ID, "restore_adb ok via "+transport)
		results = append(results, res)
	}
	return results, nil
}

// Rollout downloads & verifies the requested GitHub release APK, relays it via TCP :18190 + pm install -r -f,
// runs ADB_PROVISION, and ensures sleep/Plex-safe QuickBarService recovery.
func (m *Manager) Rollout(ctx context.Context, req RolloutRequest) ([]ActionResult, error) {
	m.rolloutMu.Lock()
	defer m.rolloutMu.Unlock()

	devs, err := m.ResolveDevices(req.Target)
	if err != nil {
		return nil, err
	}
	if req.Tag == "" {
		req.Tag = "latest"
	}

	apkInfo, err := m.EnsureReleaseAPK(ctx, req.Tag)
	if err != nil {
		return nil, fmt.Errorf("prepare release apk %q: %w", req.Tag, err)
	}

	relayLn, relayErr := m.startAPKRelay(ctx, apkInfo.LocalPath)
	if relayErr != nil {
		return nil, fmt.Errorf("start apk relay: %w", relayErr)
	}
	defer func() {
		_ = relayLn.Close()
		m.mu.Lock()
		m.relayActive = false
		m.mu.Unlock()
	}()
	relayPort := relayLn.Addr().(*net.TCPAddr).Port

	results := make([]ActionResult, 0, len(devs))
	for _, dev := range devs {
		results = append(results, m.rolloutOneDevice(ctx, dev, apkInfo, relayPort, req))
	}
	return results, nil
}

func (m *Manager) rolloutOneDevice(ctx context.Context, dev DeviceConfig, apkInfo *CachedAPK, relayPort int, req RolloutRequest) ActionResult {
	res := ActionResult{DeviceID: dev.ID, Host: dev.Host}

	advertiseHost := m.resolveAdvertiseHost(dev.Host)

	// Step 1: Pull APK via toybox nc + check sha256sum
	pullCmd := BuildApkPullCmd(advertiseHost, relayPort, apkInfo.SHA256)
	pullOut, transport, err := m.runADB(ctx, dev, pullCmd, true)
	res.Transport = transport
	if err == nil && strings.Contains(pullOut, "SHA_OK") {
		// Step 2: Install on internal flash (-r -f) to prevent/fix /mnt/expand split data
		installCmd := BuildApkInstallCmd(DefaultProvisionComp, DefaultProvisionAct)
		instOut, instTransport, instErr := m.runADB(ctx, dev, installCmd, false)
		res.Transport = instTransport
		if instErr != nil || !strings.Contains(instOut, "PM_RC=") {
			wantVer := strings.TrimPrefix(apkInfo.Tag, "v")
			if wantVer != "" && m.waitAndFinalizePostTimeoutInstall(ctx, dev, wantVer) {
				instErr = nil
				instOut = "PM_RC=0 (verified post-timeout)"
			}
		}
		res.Output = strings.TrimSpace(pullOut + "\n" + instOut)
		if instErr != nil {
			res.Error = instErr.Error()
			res.Status = "install_failed"
			m.recordAction(dev.ID, "rollout install error: "+instErr.Error())
			return res
		}
		if !strings.Contains(instOut, "PM_RC=0") {
			res.Error = instOut
			res.Status = "pm_install_failed"
			m.recordAction(dev.ID, "rollout pm failed: "+instOut)
			return res
		}

		// Step 3: Sleep-safe & Plex-safe A11y rebind
		rebindRes := m.rebindDevice(ctx, dev, false)
		if rebindRes.Status == "rebound" || rebindRes.Status == "deferred_plex" || rebindRes.Status == "skipped_asleep" {
			res.OK = true
			res.Status = "updated_" + rebindRes.Status
		} else {
			res.OK = true
			res.Status = "updated_needs_a11y"
		}
		if dev.ConfigEntryID != "" && m.ha != nil && instTransport != "ha_adb" {
			_ = m.ha.CallService(ctx, "homeassistant", "reload_config_entry", map[string]any{
				"entry_id": dev.ConfigEntryID,
			})
		}
		m.recordAction(dev.ID, fmt.Sprintf("updated to %s via %s (%s)", apkInfo.Tag, res.Transport, rebindRes.Status))
		return res
	}

	// Pull failed (e.g., Sabrina ADB closed / unreachable)
	pullErrStr := ""
	if err != nil {
		pullErrStr = err.Error()
	} else {
		pullErrStr = pullOut
	}

	if req.AllowUIFallback && dev.RemoteEntity != "" && m.ha != nil {
		fallbackRes := m.tryUIFallbackRollout(ctx, dev, apkInfo, req.Force)
		if fallbackRes.OK {
			return fallbackRes
		}
		res.Error = pullErrStr + "; ui_fallback: " + fallbackRes.Error
		res.Status = fallbackRes.Status
		return res
	}

	res.Error = pullErrStr
	res.Status = "adb_pull_failed"
	m.recordAction(dev.ID, "rollout adb failed: "+pullErrStr)
	return res
}

// waitAndFinalizePostTimeoutInstall checks whether an apparently timed-out pm install finished
// on-device, and if so cleans /data/local/tmp/q.apk and triggers headless ADB_PROVISION.
func (m *Manager) waitAndFinalizePostTimeoutInstall(ctx context.Context, dev DeviceConfig, wantVer string) bool {
	checkCmd := "dumpsys package " + DefaultPackageName + " | grep -m1 versionName="
	finalizeCmd := fmt.Sprintf(
		"rm -f /data/local/tmp/q.apk; am broadcast --include-stopped-packages -a %s -n %s --ez persistent true >/dev/null 2>&1; echo PM_RC=0",
		DefaultProvisionAct, DefaultProvisionComp,
	)
	for attempt := 0; attempt < 5; attempt++ {
		if attempt > 0 {
			timer := time.NewTimer(3 * time.Second)
			select {
			case <-ctx.Done():
				timer.Stop()
				return false
			case <-timer.C:
			}
		}
		out, _, err := m.runADB(ctx, dev, checkCmd, false)
		if err == nil && strings.Contains(out, "versionName="+wantVer) {
			_, _, _ = m.runADB(ctx, dev, finalizeCmd, false)
			return true
		}
	}
	return false
}

func (m *Manager) tryUIFallbackRollout(ctx context.Context, dev DeviceConfig, apkInfo *CachedAPK, force bool) ActionResult {
	res := ActionResult{DeviceID: dev.ID, Host: dev.Host, Transport: "ha_remote"}
	_ = m.refreshDeviceStates(ctx, dev)

	m.mu.RLock()
	sensor := m.states[dev.SensorEntity]
	remoteSt := m.states[dev.RemoteEntity]
	m.mu.RUnlock()

	if remoteSt == nil || remoteSt.State == "unavailable" || remoteSt.State == "unknown" {
		res.Status = "remote_unavailable"
		res.Error = "remote entity unavailable"
		return res
	}

	if sensor != nil {
		fg := stringAttr(sensor.Attributes, "foreground_app")
		verCode := intAttr(sensor.Attributes, "version_code")
		if !force && fg != "" && !strings.Contains(fg, "launcher") {
			res.Status = "skipped_foreground_app"
			res.Error = "foreground app active: " + fg
			return res
		}
		if verCode < 44 {
			// Prior to v1.8.8 (44), deep link scheme kjmquickbars://update isn't registered yet.
			res.Status = "adb_required_for_pre_v188"
			res.Error = fmt.Sprintf("device version_code %d < 44 lacks kjmquickbars:// deep link; enable ADB Wireless Debugging once", verCode)
			return res
		}
	}

	err := m.ha.CallService(ctx, "remote", "turn_on", map[string]any{
		"entity_id": dev.RemoteEntity,
		"activity":  "kjmquickbars://update",
	})
	if err != nil {
		res.Status = "remote_launch_failed"
		res.Error = err.Error()
		return res
	}
	res.OK = true
	res.Status = "launched_ota_deeplink_" + apkInfo.Tag
	m.recordAction(dev.ID, "launched kjmquickbars://update via "+dev.RemoteEntity)
	return res
}

// runADB executes shellCmd preferring HA androidtv.adb_command (avoiding :5555 single-client lock),
// falling back to direct Go TCP :5555 and mDNS TLS + tcpip:5555 when HA is unavailable.
func (m *Manager) runADB(ctx context.Context, dev DeviceConfig, shellCmd string, tryMDNS bool) (string, string, error) {
	if m.ha != nil && dev.ADBMediaPlayer != "" {
		_ = m.refreshEntity(ctx, dev.ADBMediaPlayer)
		m.mu.RLock()
		adbSt := m.states[dev.ADBMediaPlayer]
		m.mu.RUnlock()
		if adbSt != nil && adbSt.State != "" && adbSt.State != "unavailable" && adbSt.State != "unknown" {
			adbCtx, cancel := context.WithTimeout(ctx, 20*time.Second)
			out, err := m.ha.AndroidTVADBCommand(adbCtx, dev.ADBMediaPlayer, shellCmd)
			cancel()
			if err == nil {
				return out, "ha_adb", nil
			}
			m.logger.Warn("HA androidtv.adb_command failed; falling back to direct ADB",
				"device", dev.ID, "err", err)
		}
	}

	if m.signer == nil {
		return "", "none", errors.New("HA androidtv unavailable and direct ADB signer not loaded")
	}

	tcpCtx, cancelTCP := context.WithTimeout(ctx, 18*time.Second)
	out, tcpErr := adb.RunShellTCP(tcpCtx, net.JoinHostPort(dev.Host, "5555"), m.signer, shellCmd)
	cancelTCP()
	if tcpErr == nil {
		return out, "direct_tcp", nil
	}

	if !tryMDNS {
		return "", "direct_tcp", tcpErr
	}

	discCtx, cancelDisc := context.WithTimeout(ctx, 4*time.Second)
	tlsPort, discErr := mdns.DiscoverADBTLS(discCtx, dev.Host)
	cancelDisc()
	if discErr != nil {
		return "", "mdns_tls", fmt.Errorf("direct tcp (%v) and mDNS TLS (%v) both failed", tcpErr, discErr)
	}

	tlsCtx, cancelTLS := context.WithTimeout(ctx, 25*time.Second)
	out, tlsErr := adb.RunShellTLSAndRestore5555(tlsCtx, net.JoinHostPort(dev.Host, strconv.Itoa(tlsPort)), m.signer, shellCmd, true)
	cancelTLS()
	if tlsErr != nil {
		return "", "mdns_tls", tlsErr
	}
	return out, "mdns_tls", nil
}

// EnsureReleaseAPK fetches release metadata from GitHub, downloads the app APK (skipping shieldlocator),
// and verifies SHA-256 against the .sha256 sidecar asset when available.
func (m *Manager) EnsureReleaseAPK(ctx context.Context, tag string) (*CachedAPK, error) {
	apiURL := fmt.Sprintf("https://api.github.com/repos/%s/releases/latest", m.cfg.GitHubRepo)
	if tag != "" && !strings.EqualFold(tag, "latest") {
		apiURL = fmt.Sprintf("https://api.github.com/repos/%s/releases/tags/%s", m.cfg.GitHubRepo, tag)
	}

	req, err := http.NewRequestWithContext(ctx, http.MethodGet, apiURL, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/vnd.github+json")
	req.Header.Set("User-Agent", "kjm-Quickbars-Fleetd")

	resp, err := m.httpClient.Do(req)
	if err != nil {
		return nil, fmt.Errorf("github release api: %w", err)
	}
	defer resp.Body.Close()

	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		b, _ := io.ReadAll(io.LimitReader(resp.Body, 512))
		return nil, fmt.Errorf("github release api HTTP %d: %s", resp.StatusCode, strings.TrimSpace(string(b)))
	}

	var rel struct {
		TagName string        `json:"tag_name"`
		Assets  []GitHubAsset `json:"assets"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&rel); err != nil {
		return nil, fmt.Errorf("decode release json: %w", err)
	}

	apkAsset, shaAsset, err := SelectAppApkAsset(rel.Assets)
	if err != nil {
		return nil, err
	}

	var wantSHA string
	if shaAsset != nil {
		shaText, err := m.fetchText(ctx, shaAsset.BrowserDownloadURL)
		if err != nil {
			return nil, fmt.Errorf("download sha256 %s: %w", shaAsset.Name, err)
		}
		fields := strings.Fields(shaText)
		if len(fields) > 0 && len(fields[0]) == 64 {
			wantSHA = strings.ToLower(fields[0])
		}
	}

	if err := os.MkdirAll(m.cfg.CacheDir, 0o755); err != nil {
		return nil, fmt.Errorf("create cache dir: %w", err)
	}
	localPath := filepath.Join(m.cfg.CacheDir, fmt.Sprintf("%s-%s", rel.TagName, apkAsset.Name))

	// Reuse verified cached file if already on disk.
	if st, statErr := os.Stat(localPath); statErr == nil && st.Size() > 0 {
		if existingSHA, shaErr := fileSHA256(localPath); shaErr == nil {
			if wantSHA == "" || existingSHA == wantSHA {
				info := &CachedAPK{
					Tag:       rel.TagName,
					AssetName: apkAsset.Name,
					LocalPath: localPath,
					SHA256:    existingSHA,
					Size:      st.Size(),
					FetchedAt: time.Now().Format(time.RFC3339),
				}
				m.mu.Lock()
				m.cachedAPK = info
				m.mu.Unlock()
				return info, nil
			}
		}
	}

	tmpPath := localPath + ".tmp"
	size, gotSHA, err := m.downloadFileAndHash(ctx, apkAsset.BrowserDownloadURL, tmpPath)
	if err != nil {
		_ = os.Remove(tmpPath)
		return nil, fmt.Errorf("download apk %s: %w", apkAsset.Name, err)
	}
	if wantSHA != "" && gotSHA != wantSHA {
		_ = os.Remove(tmpPath)
		return nil, fmt.Errorf("apk sha256 mismatch: got %s want %s", gotSHA, wantSHA)
	}
	if err := os.Rename(tmpPath, localPath); err != nil {
		_ = os.Remove(tmpPath)
		return nil, fmt.Errorf("rename cached apk: %w", err)
	}

	info := &CachedAPK{
		Tag:       rel.TagName,
		AssetName: apkAsset.Name,
		LocalPath: localPath,
		SHA256:    gotSHA,
		Size:      size,
		FetchedAt: time.Now().Format(time.RFC3339),
	}
	m.mu.Lock()
	m.cachedAPK = info
	m.mu.Unlock()
	return info, nil
}

// SelectAppApkAsset picks the main QuickBars APK (never shieldlocator) and optional companion .sha256.
func SelectAppApkAsset(assets []GitHubAsset) (*GitHubAsset, *GitHubAsset, error) {
	var best *GitHubAsset
	for i := range assets {
		a := &assets[i]
		ln := strings.ToLower(a.Name)
		if !strings.HasSuffix(ln, ".apk") {
			continue
		}
		if strings.Contains(ln, "shieldlocator") || strings.Contains(ln, "locator") || strings.Contains(ln, "fleetd") {
			continue
		}
		if strings.Contains(ln, "app") || strings.Contains(ln, "quickbars") {
			best = a
			break
		}
		if best == nil {
			best = a
		}
	}
	if best == nil {
		return nil, nil, errors.New("no main app .apk asset found in release")
	}

	wantSHA := strings.ToLower(best.Name + ".sha256")
	var shaAsset *GitHubAsset
	for i := range assets {
		if strings.ToLower(assets[i].Name) == wantSHA {
			shaAsset = &assets[i]
			break
		}
	}
	return best, shaAsset, nil
}

// startAPKRelay listens on RelayPort and streams localPath cleanly using CloseWrite() + client EOF drain
// so toybox nc on Shield TV never loses tail bytes to TCP RST.
func (m *Manager) startAPKRelay(ctx context.Context, localPath string) (net.Listener, error) {
	addr := fmt.Sprintf(":%d", m.cfg.RelayPort)
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return nil, err
	}

	m.mu.Lock()
	m.relayActive = true
	m.mu.Unlock()

	go func() {
		<-ctx.Done()
		_ = ln.Close()
	}()

	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			go serveOneRelayConn(conn, localPath, m.logger)
		}
	}()
	return ln, nil
}

func serveOneRelayConn(conn net.Conn, localPath string, logger *slog.Logger) {
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(45 * time.Second))

	f, err := os.Open(localPath)
	if err != nil {
		logger.Error("apk relay open file failed", "err", err)
		return
	}
	defer f.Close()

	if _, err := io.Copy(conn, f); err != nil {
		logger.Warn("apk relay copy failed", "remote", conn.RemoteAddr(), "err", err)
		return
	}
	if tc, ok := conn.(*net.TCPConn); ok {
		_ = tc.CloseWrite()
	}
	// Hold socket until toybox nc closes stdin/EOF after sleep or read deadline expires.
	_ = conn.SetReadDeadline(time.Now().Add(8 * time.Second))
	_, _ = io.Copy(io.Discard, io.LimitReader(conn, 1024))
}

// BuildSleepSafeRebindCmd builds a POSIX shell command for Android that preserves all other
// accessibility services (e.g., Projectivy), checks Awake/Plex unless forced, recovers stopped
// headless services while asleep without mutating A11y, and cycles QuickBarService safely when awake.
func BuildSleepSafeRebindCmd(serviceComponent string, force bool) string {
	var guard string
	if !force {
		guard = `w=$(dumpsys power | grep -m1 'mWakefulness=' | tr -d '\r'); ` +
			`case "$w" in *Awake*) ;; *) ` +
			`if [ -z "$(pidof dev.trooped.tvquickbars)" ]; then ` +
			`am broadcast --include-stopped-packages -a dev.trooped.tvquickbars.ADB_PROVISION ` +
			`-n dev.trooped.tvquickbars/.receivers.AdbProvisionReceiver --ez persistent true >/dev/null 2>&1 || true; ` +
			`fi; echo "SKIP_ASLEEP:$w"; exit 0;; esac; ` +
			`fg=$(dumpsys window displays | grep -E 'mCurrentFocus|mFocusedApp' | head -n2 | tr -d '\r'); ` +
			`case "$fg" in *com.plexapp.android*) echo "DEFER_PLEX"; exit 0;; esac; `
	}
	return guard +
		`svc="` + serviceComponent + `"; ` +
		`cur=$(settings get secure enabled_accessibility_services | tr -d '\r'); ` +
		`[ "$cur" = "null" ] && cur=""; ` +
		`filtered=""; OLDIFS="$IFS"; IFS=":"; ` +
		`for s in $cur; do ` +
		`case "$s" in ` +
		`""|null|dev.trooped.tvquickbars/*) continue ;; ` +
		`"com.spocky.projengmenu/.services.ProjectivyAccessibilityService") ` +
		`s="com.spocky.projengmenu/com.spocky.projengmenu.services.ProjectivyAccessibilityService" ;; ` +
		`esac; ` +
		`filtered="${filtered:+$filtered:}$s"; ` +
		`done; ` +
		`IFS="$OLDIFS"; ` +
		`settings put secure enabled_accessibility_services "$filtered"; ` +
		`sleep 1; ` +
		`settings put secure enabled_accessibility_services "${filtered:+$filtered:}$svc"; ` +
		`settings put secure accessibility_enabled 1; ` +
		`sleep 1; ` +
		`am broadcast --include-stopped-packages -a dev.trooped.tvquickbars.ADB_PROVISION ` +
		`-n dev.trooped.tvquickbars/.receivers.AdbProvisionReceiver --ez persistent true >/dev/null 2>&1 || true; ` +
		`echo "REBOUND"`
}

// BuildApkPullCmd checks whether /data/local/tmp/q.apk already matches expectedSHA256,
// otherwise pulls it over toybox nc and verifies sha256sum on the TV.
func BuildApkPullCmd(advertiseHost string, port int, expectedSHA256 string) string {
	return fmt.Sprintf(
		`got=$(/system/bin/sha256sum /data/local/tmp/q.apk 2>/dev/null | cut -d' ' -f1); `+
			`if [ "$got" != "%s" ]; then `+
			`rm -f /data/local/tmp/q.apk; (sleep 4) | /system/bin/nc -w 10 %s %d > /data/local/tmp/q.apk; `+
			`got=$(/system/bin/sha256sum /data/local/tmp/q.apk 2>/dev/null | cut -d' ' -f1); fi; `+
			`if [ "$got" = "%s" ]; then echo "SHA_OK:$got"; else echo "SHA_ERR:got=$got:want=%s"; rm -f /data/local/tmp/q.apk; exit 1; fi`,
		expectedSHA256, advertiseHost, port, expectedSHA256, expectedSHA256,
	)
}

// BuildApkInstallCmd installs /data/local/tmp/q.apk onto internal flash (-r -f) and wakes QuickBars headless HA connection.
func BuildApkInstallCmd(provisionComponent, provisionAction string) string {
	return fmt.Sprintf(
		`out=$(pm install -r -f /data/local/tmp/q.apk 2>&1); rc=$?; rm -f /data/local/tmp/q.apk; echo "PM_RC=$rc $out"; `+
			`if [ "$rc" -eq 0 ]; then am broadcast --include-stopped-packages -a %s -n %s --ez persistent true >/dev/null 2>&1; fi`,
		provisionAction, provisionComponent,
	)
}

// BuildLocatorCmd builds the Shield native locator or Sabrina ShieldLocator ADB invocation command.
func BuildLocatorCmd(deviceType, mode, mac string) string {
	dt := strings.ToLower(strings.TrimSpace(deviceType))
	m := strings.ToLower(strings.TrimSpace(mode))
	if m != "stop" {
		m = "start"
	}
	if dt == "sabrina" {
		cmd := fmt.Sprintf(`am start -n %s --es mode %s`, DefaultLocatorComp, m)
		if mac != "" {
			cmd += fmt.Sprintf(` --es mac %s`, mac)
		}
		return cmd
	}
	if m == "stop" {
		return `am broadcast -a com.nvidia.action.LOCATE_ACCESSORIES_STOP -n com.nvidia.blakepairing/.receivers.LocatorReceiver`
	}
	return `am start -n com.nvidia.remotelocator/.ShieldRemoteLocatorActivity`
}

// BuildShieldRamOptimizeCmd configures NVIDIA SHIELD Android TV to keep at most 1 cached
// background app (preserving active Plex/YouTube without holding stale background apps in RAM).
func BuildShieldRamOptimizeCmd() string {
	return `settings put global always_finish_activities 0; device_config put activity_manager max_cached_processes 1; settings put global activity_manager_constants max_cached_processes=1; echo RAM_OPT_OK`
}

// BuildLocatorStatusCmd reports Shield Locator install & accessibility state.
func BuildLocatorStatusCmd() string {
	return `pm path dev.antigravity.shieldlocator 2>/dev/null; settings get secure enabled_accessibility_services`
}

func (m *Manager) resolveAdvertiseHost(targetHost string) string {
	if strings.TrimSpace(m.cfg.AdvertiseHost) != "" {
		return strings.TrimSpace(m.cfg.AdvertiseHost)
	}
	conn, err := net.DialTimeout("udp", net.JoinHostPort(targetHost, "5555"), 2*time.Second)
	if err == nil {
		defer conn.Close()
		if ua, ok := conn.LocalAddr().(*net.UDPAddr); ok && ua.IP != nil && !ua.IP.IsLoopback() {
			return ua.IP.String()
		}
	}
	return "192.168.1.146"
}

func (m *Manager) refreshDeviceStates(ctx context.Context, dev DeviceConfig) error {
	for _, eid := range []string{dev.SensorEntity, dev.ADBMediaPlayer, dev.RemoteEntity} {
		if eid != "" {
			_ = m.refreshEntity(ctx, eid)
		}
	}
	return nil
}

func (m *Manager) refreshEntity(ctx context.Context, entityID string) error {
	if m.ha == nil || entityID == "" {
		return nil
	}
	st, err := m.ha.GetState(ctx, entityID)
	if err != nil {
		return err
	}
	m.mu.Lock()
	m.states[entityID] = st
	m.mu.Unlock()
	return nil
}

func (m *Manager) isDevicePlayingPlexLocked(dev DeviceConfig) bool {
	if sensor := m.states[dev.SensorEntity]; sensor != nil {
		fg := strings.ToLower(stringAttr(sensor.Attributes, "foreground_app"))
		if strings.Contains(fg, "plex") {
			return true
		}
	}
	if adbSt := m.states[dev.ADBMediaPlayer]; adbSt != nil && strings.EqualFold(adbSt.State, "playing") {
		app := strings.ToLower(stringAttr(adbSt.Attributes, "app_id") + " " + stringAttr(adbSt.Attributes, "app_name"))
		if strings.Contains(app, "plex") {
			return true
		}
	}
	return false
}

func (m *Manager) recordAction(devID, action string) {
	m.mu.Lock()
	m.lastAction[devID] = action
	m.lastActionAt[devID] = time.Now()
	m.mu.Unlock()
}

func (m *Manager) fetchText(ctx context.Context, rawURL string) (string, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, rawURL, nil)
	if err != nil {
		return "", err
	}
	resp, err := m.httpClient.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return "", fmt.Errorf("HTTP %d", resp.StatusCode)
	}
	b, err := io.ReadAll(io.LimitReader(resp.Body, 4096))
	return string(b), err
}

func (m *Manager) downloadFileAndHash(ctx context.Context, rawURL, dst string) (int64, string, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, rawURL, nil)
	if err != nil {
		return 0, "", err
	}
	resp, err := m.httpClient.Do(req)
	if err != nil {
		return 0, "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return 0, "", fmt.Errorf("HTTP %d", resp.StatusCode)
	}

	out, err := os.Create(dst)
	if err != nil {
		return 0, "", err
	}
	h := sha256.New()
	n, copyErr := io.Copy(io.MultiWriter(out, h), resp.Body)
	closeErr := out.Close()
	if copyErr != nil {
		return 0, "", copyErr
	}
	if closeErr != nil {
		return 0, "", closeErr
	}
	return n, hex.EncodeToString(h.Sum(nil)), nil
}

func fileSHA256(path string) (string, error) {
	f, err := os.Open(path)
	if err != nil {
		return "", err
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return "", err
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}

func boolAttr(m map[string]any, key string) (bool, bool) {
	if m == nil {
		return false, false
	}
	v, ok := m[key]
	if !ok || v == nil {
		return false, false
	}
	if b, ok := v.(bool); ok {
		return b, true
	}
	return false, false
}

func stringAttr(m map[string]any, key string) string {
	if m == nil {
		return ""
	}
	if s, ok := m[key].(string); ok {
		return s
	}
	return ""
}

func intAttr(m map[string]any, key string) int {
	if m == nil {
		return 0
	}
	switch v := m[key].(type) {
	case int:
		return v
	case int64:
		return int(v)
	case float64:
		return int(v)
	case json.Number:
		n, _ := v.Int64()
		return int(n)
	}
	return 0
}

func stringVal(m map[string]any, key string) string {
	return stringAttr(m, key)
}

func boolVal(m map[string]any, key string) bool {
	b, _ := boolAttr(m, key)
	return b
}
