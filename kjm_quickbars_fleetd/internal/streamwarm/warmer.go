package streamwarm

import (
	"bufio"
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/url"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	DefaultRTSPAddr          = "127.0.0.1:8554"
	DefaultGo2RTCAPIBase     = "http://127.0.0.1:1984"
	DefaultPrewarmTTL        = 90 * time.Second
	DefaultFailCooldown      = 10 * time.Minute
	DefaultTransientCooldown = 45 * time.Second
	DefaultRateLimitCooldown = 60 * time.Second
	DefaultNestWHEPTimeout   = 12 * time.Second
	DefaultNestFrameTimeout  = 6500 * time.Millisecond
	DefaultFrameMaxAge       = 15 * time.Second
	DefaultFrameMaxStale     = 120 * time.Second
	DefaultFrameTick         = 1000 * time.Millisecond
	DefaultRTSPReadDead      = 45 * time.Second
	DefaultOPTIONSKeepalv    = 25 * time.Second
)

// ErrRateLimited indicates upstream Nest SDM returned HTTP 429 / RESOURCE_EXHAUSTED and cooldown is active.
var ErrRateLimited = errors.New("stream temporarily rate-limited (429 cooldown)")

// DefaultPersistentStreams are kept permanently warm on 127.0.0.1:8554 so Reolink sub-streams
// and TrackMix H.265 1080p telephoto zoom feeds immediately deliver an IDR keyframe + cached JPEG.
var DefaultPersistentStreams = []string{
	"front_door",
	"porch_left",
	"porch_zoom_hd",
	"grill_corner_left",
	"grill_zoom_hd",
}

// Config configures the stream Warmer, JPEG snapshot cache, and WHEP signaling proxy.
type Config struct {
	RTSPAddr          string
	Go2RTCAPIBase     string
	PersistentStreams []string
	AnyTVAwake        func() bool
	FrameInterval     time.Duration
	FrameMaxAge       time.Duration
	FrameMaxStale     time.Duration
	Logger            *slog.Logger
}

// Stats summarizes currently warm RTSP sessions and cached RAM snapshots.
type Stats struct {
	WarmStreams  []string `json:"warm_streams"`
	WarmCount    int      `json:"warm_stream_count"`
	CachedFrames int      `json:"cached_frames"`
}

type frameEntry struct {
	data      []byte
	fetchedAt time.Time
}

type inflightFrame struct {
	done chan struct{}
	data []byte
	err  error
}

type streamWorker struct {
	stream     string
	persistent bool
	warm       bool
	expiresAt  time.Time
	cancel     context.CancelFunc
}

// Warmer maintains persistent/TTL pure-Go RTSP TCP interleaved reader sessions against go2rtc,
// an in-memory JPEG snapshot cache, and an allowlisted WHEP WebRTC signaling proxy.
type Warmer struct {
	rtspAddr          string
	apiBase           string
	persistentStreams []string
	anyTVAwake        func() bool
	frameInterval     time.Duration
	frameMaxAge       time.Duration
	frameMaxStale     time.Duration
	logger            *slog.Logger
	frameClient       *http.Client
	webrtcClient      *http.Client

	rootCtx context.Context

	mu             sync.RWMutex
	workers        map[string]*streamWorker
	frames         map[string]frameEntry
	inflightFrames map[string]*inflightFrame
	cooldownUntil  map[string]time.Time
	rateLimitUntil map[string]time.Time
}

// New creates and starts a Warmer tied to ctx.
func New(ctx context.Context, cfg Config) *Warmer {
	if ctx == nil {
		ctx = context.Background()
	}
	if strings.TrimSpace(cfg.RTSPAddr) == "" {
		cfg.RTSPAddr = DefaultRTSPAddr
	}
	if strings.TrimSpace(cfg.Go2RTCAPIBase) == "" {
		cfg.Go2RTCAPIBase = DefaultGo2RTCAPIBase
	} else {
		cfg.Go2RTCAPIBase = strings.TrimRight(strings.TrimSpace(cfg.Go2RTCAPIBase), "/")
	}
	streams := cfg.PersistentStreams
	if streams == nil {
		streams = DefaultPersistentStreams
	}
	validPersist := make([]string, 0, len(streams))
	for _, s := range streams {
		if IsValidStreamName(s) {
			validPersist = append(validPersist, s)
		}
	}
	if cfg.FrameInterval <= 0 {
		cfg.FrameInterval = DefaultFrameTick
	}
	if cfg.FrameMaxAge <= 0 {
		cfg.FrameMaxAge = DefaultFrameMaxAge
	}
	if cfg.FrameMaxStale <= 0 {
		cfg.FrameMaxStale = DefaultFrameMaxStale
	}
	if cfg.Logger == nil {
		cfg.Logger = slog.Default()
	}

	w := &Warmer{
		rtspAddr:          cfg.RTSPAddr,
		apiBase:           cfg.Go2RTCAPIBase,
		persistentStreams: validPersist,
		anyTVAwake:        cfg.AnyTVAwake,
		frameInterval:     cfg.FrameInterval,
		frameMaxAge:       cfg.FrameMaxAge,
		frameMaxStale:     cfg.FrameMaxStale,
		logger:            cfg.Logger,
		frameClient:       &http.Client{Timeout: 7500 * time.Millisecond},
		webrtcClient:      &http.Client{Timeout: 15 * time.Second},
		rootCtx:           ctx,
		workers:        make(map[string]*streamWorker),
		frames:         make(map[string]frameEntry),
		inflightFrames: make(map[string]*inflightFrame),
		cooldownUntil:  make(map[string]time.Time),
		rateLimitUntil: make(map[string]time.Time),
	}

	for _, s := range w.persistentStreams {
		w.startWorker(s, true, time.Time{})
	}
	go w.runFrameRefresher()
	return w
}

// IsValidStreamName restricts stream names strictly to lowercase ASCII alphanumerics + underscores
// (1..64 chars), blocking URLs, path traversal, query params, and go2rtc `exec:` sources.
func IsValidStreamName(stream string) bool {
	if len(stream) == 0 || len(stream) > 64 {
		return false
	}
	for i := 0; i < len(stream); i++ {
		c := stream[i]
		isLower := c >= 'a' && c <= 'z'
		isDigit := c >= '0' && c <= '9'
		if !isLower && !isDigit && c != '_' {
			return false
		}
	}
	return true
}

// MapWebRTCStream maps FFmpeg-wrapped RTSP stream names (e.g. `nest_garage`) onto direct raw WebRTC
// streams (`nest_garage_raw`) while leaving native streams unchanged.
func MapWebRTCStream(src string) string {
	if strings.HasPrefix(src, "nest_") && !strings.HasSuffix(src, "_raw") {
		return src + "_raw"
	}
	return src
}

// OfferSupportsH265 reports whether an SDP offer advertises H.265/HEVC RTP payload reception.
func OfferSupportsH265(offerSDP []byte) bool {
	if len(offerSDP) == 0 {
		return false
	}
	upper := bytes.ToUpper(offerSDP)
	return bytes.Contains(upper, []byte("H265/90000")) || bytes.Contains(upper, []byte("HEVC/90000"))
}

var legacyH264FallbackStreams = map[string]string{
	"porch_zoom_hd": "porch_right",
	"porch_wide_4k": "porch_left",
	"grill_zoom_hd": "grill_corner_right",
	"grill_wide_4k": "grill_corner_left",
}

// MapWebRTCStreamForOffer maps Nest streams to raw WebRTC sources and transparently falls back from
// HEVC HD streams to their matching H.264 sub-stream when a legacy client's SDP offer omits H265/90000.
func MapWebRTCStreamForOffer(src string, offerSDP []byte) string {
	mapped := MapWebRTCStream(src)
	if fallback, isHevcStream := legacyH264FallbackStreams[mapped]; isHevcStream && !OfferSupportsH265(offerSDP) {
		return fallback
	}
	return mapped
}

var frameCacheAliases = map[string]string{
	"porch_wide":         "porch_left",
	"porch_wide_4k":      "porch_left",
	"porch_zoom":         "porch_left",
	"porch_zoom_hd":      "porch_left",
	"porch_right":        "porch_left",
	"grill_wide":         "grill_corner_left",
	"grill_wide_4k":      "grill_corner_left",
	"grill_zoom":         "grill_corner_left",
	"grill_zoom_hd":      "grill_corner_left",
	"grill_corner_right": "grill_corner_left",
}

func resolveFrameCacheStream(stream string) string {
	mapped := MapWebRTCStream(stream)
	if alias, ok := frameCacheAliases[mapped]; ok {
		return alias
	}
	return mapped
}

// IsValidJPEG checks that b starts with JPEG SOI (0xFFD8) and ends with EOI (0xFFD9).
func IsValidJPEG(b []byte) bool {
	n := len(b)
	return n > 4 && b[0] == 0xFF && b[1] == 0xD8 && b[n-2] == 0xFF && b[n-1] == 0xD9
}

var nestPrewarmEntities = map[string]string{
	"event.front_door_front_door_camera_motion": "nest_front_door_raw",
	"event.front_door_front_door_camera_chime":  "nest_front_door_raw",
	"event.garage_motion":                       "nest_garage_raw",
	"event.garage_chime":                        "nest_garage_raw",
	"binary_sensor.garage_person_occupancy":     "nest_garage_raw",
	"event.backyard_motion":                                  "nest_backyard_raw",
	"binary_sensor.backyard_person_occupancy":                "nest_backyard_raw",
	"event.driveway_motion":                                  "nest_driveway_raw",
	"binary_sensor.driveway_person_occupancy":                "nest_driveway_raw",
	"event.kitchen_motion":                                   "nest_kitchen_raw",
	"binary_sensor.kitchen_person_occupancy":                 "nest_kitchen_raw",
	"event.baby_room_camera_motion":                          "nest_baby_room_raw",
	"binary_sensor.baby_room_person_occupancy":               "nest_baby_room_raw",
	"switch.quickbars_nest_backyard_person_fallback":         "nest_backyard_raw",
	"binary_sensor.quickbars_nest_backyard_person_fallback":  "nest_backyard_raw",
	"switch.quickbars_nest_front_door_person_fallback":       "nest_front_door_raw",
	"binary_sensor.quickbars_nest_front_door_person_fallback": "nest_front_door_raw",
	"switch.quickbars_nest_front_door_chime_fallback":        "nest_front_door_raw",
	"binary_sensor.quickbars_nest_front_door_chime_fallback": "nest_front_door_raw",
	"switch.quickbars_nest_garage_person_fallback":           "nest_garage_raw",
	"binary_sensor.quickbars_nest_garage_person_fallback":    "nest_garage_raw",
	"switch.quickbars_nest_garage_chime_fallback":            "nest_garage_raw",
	"binary_sensor.quickbars_nest_garage_chime_fallback":     "nest_garage_raw",
	"switch.quickbars_nest_driveway_person_fallback":         "nest_driveway_raw",
	"binary_sensor.quickbars_nest_driveway_person_fallback":  "nest_driveway_raw",
}

// NestStreamForStateChange inspects a Home Assistant state transition against an exact allowlist
// of camera/Nest entities (ignoring ZHA PIR room sensors) and returns the matching `nest_*_raw`
// stream to pre-warm on fresh motion/chime events, or "" if stale/unrelated.
func NestStreamForStateChange(entityID, newState, oldState string) string {
	return NestStreamForStateChangeAt(entityID, newState, oldState, time.Now())
}

// NestStreamForStateChangeAt inspects a Home Assistant state transition at now against an exact
// allowlist of camera/Nest entities and returns the matching `nest_*_raw` stream, rejecting stale
// or restored historical `event.*` timestamps older than 30 seconds.
func NestStreamForStateChangeAt(entityID, newState, oldState string, now time.Time) string {
	id := strings.ToLower(strings.TrimSpace(entityID))
	if id == "" {
		return ""
	}
	rawNew := strings.TrimSpace(newState)
	rawOld := strings.TrimSpace(oldState)
	ns := strings.ToLower(rawNew)
	os := strings.ToLower(rawOld)

	switch {
	case strings.HasPrefix(id, "binary_sensor."), strings.HasPrefix(id, "switch."):
		if ns != "on" || os == "on" {
			return ""
		}
	case strings.HasPrefix(id, "event."):
		if ns == "" || ns == "unavailable" || ns == "unknown" || os == "" || os == "unavailable" || rawNew == rawOld {
			return ""
		}
		ts, ok := parseEventTimestamp(rawNew)
		if !ok {
			return ""
		}
		age := now.Sub(ts)
		if age < -10*time.Second || age > 30*time.Second {
			return ""
		}
	default:
		return ""
	}

	return nestPrewarmEntities[id]
}

func parseEventTimestamp(raw string) (time.Time, bool) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return time.Time{}, false
	}
	for _, layout := range []string{time.RFC3339Nano, time.RFC3339} {
		if ts, err := time.Parse(layout, s); err == nil {
			return ts, true
		}
	}
	for _, layout := range []string{"2006-01-02T15:04:05.999999999", "2006-01-02T15:04:05"} {
		if ts, err := time.ParseInLocation(layout, s, time.UTC); err == nil {
			return ts, true
		}
	}
	return time.Time{}, false
}

// Prewarm explicitly activates or extends an RTSP warmer session for stream (clearing any failure cooldown).
// Returns started=true only when a new worker was launched.
func (w *Warmer) Prewarm(stream string, ttl time.Duration) (bool, error) {
	if !IsValidStreamName(stream) {
		return false, fmt.Errorf("invalid stream name %q", stream)
	}
	if ttl <= 0 {
		ttl = DefaultPrewarmTTL
	}
	deadline := time.Now().Add(ttl)

	w.mu.Lock()
	delete(w.cooldownUntil, stream)
	if existing, ok := w.workers[stream]; ok {
		if !existing.persistent && deadline.After(existing.expiresAt) {
			existing.expiresAt = deadline
		}
		w.mu.Unlock()
		return false, nil
	}
	w.mu.Unlock()

	started := w.startWorker(stream, false, deadline)
	return started, nil
}

// PrewarmAuto event-prewarms stream only when at least one TV is awake and stream is not in failure cooldown.
// Returns started=true only when a new worker was launched.
func (w *Warmer) PrewarmAuto(stream string, ttl time.Duration) (bool, error) {
	if !IsValidStreamName(stream) {
		return false, fmt.Errorf("invalid stream name %q", stream)
	}
	if w.anyTVAwake != nil && !w.anyTVAwake() {
		return false, nil
	}
	if ttl <= 0 {
		ttl = DefaultPrewarmTTL
	}
	now := time.Now()
	deadline := now.Add(ttl)

	w.mu.Lock()
	if until, inCooldown := w.cooldownUntil[stream]; inCooldown && now.Before(until) {
		w.mu.Unlock()
		return false, nil
	}
	if existing, ok := w.workers[stream]; ok {
		if !existing.persistent && deadline.After(existing.expiresAt) {
			existing.expiresAt = deadline
		}
		w.mu.Unlock()
		return false, nil
	}
	w.mu.Unlock()

	started := w.startWorker(stream, false, deadline)
	return started, nil
}

// SnapshotStats returns the sorted list of currently warm streams and cached RAM frame count.
func (w *Warmer) SnapshotStats() Stats {
	w.mu.RLock()
	defer w.mu.RUnlock()

	warm := make([]string, 0, len(w.workers))
	for name, wk := range w.workers {
		if wk.warm {
			warm = append(warm, name)
		}
	}
	sort.Strings(warm)
	return Stats{
		WarmStreams:  warm,
		WarmCount:    len(warm),
		CachedFrames: len(w.frames),
	}
}

// GetFrame returns a valid JPEG snapshot from the RAM cache (<2ms when fresh) or coalesces
// concurrent misses into a single upstream go2rtc `/api/frame.jpeg?src=<stream>` request.
func (w *Warmer) GetFrame(ctx context.Context, stream string) (data []byte, hit bool, err error) {
	jpg, cacheStatus, err := w.GetFrameWithStatus(ctx, stream)
	return jpg, cacheStatus == "HIT", err
}

// GetFrameWithStatus returns a valid JPEG snapshot with cache status `"HIT"`, `"MISS"`, or `"STALE"`
// (serving a bounded stale cached frame when upstream transiently fails or rate-limits).
func (w *Warmer) GetFrameWithStatus(ctx context.Context, stream string) (data []byte, cacheStatus string, err error) {
	if !IsValidStreamName(stream) {
		return nil, "MISS", fmt.Errorf("invalid stream name %q", stream)
	}
	mapped := resolveFrameCacheStream(stream)
	if ctx == nil {
		ctx = w.rootCtx
	}

	now := time.Now()
	var staleFallback []byte
	w.mu.RLock()
	for i, key := range []string{mapped, stream} {
		if i == 1 && mapped == stream {
			continue
		}
		if ent, ok := w.frames[key]; ok && IsValidJPEG(ent.data) {
			age := now.Sub(ent.fetchedAt)
			if age <= w.frameMaxAge {
				cp := make([]byte, len(ent.data))
				copy(cp, ent.data)
				w.mu.RUnlock()
				return cp, "HIT", nil
			}
			if staleFallback == nil && w.frameMaxStale > 0 && age <= w.frameMaxStale {
				staleFallback = make([]byte, len(ent.data))
				copy(staleFallback, ent.data)
			}
		}
	}
	w.mu.RUnlock()

	if strings.HasPrefix(mapped, "nest_") && w.isRateLimited(mapped) {
		if len(staleFallback) > 0 {
			return staleFallback, "STALE", nil
		}
		return nil, "MISS", ErrRateLimited
	}

	w.mu.Lock()
	if w.inflightFrames == nil {
		w.inflightFrames = make(map[string]*inflightFrame)
	}
	if existing, ok := w.inflightFrames[mapped]; ok {
		w.mu.Unlock()
		select {
		case <-existing.done:
			if existing.err != nil {
				if len(staleFallback) > 0 {
					return staleFallback, "STALE", nil
				}
				return nil, "MISS", existing.err
			}
			cp := make([]byte, len(existing.data))
			copy(cp, existing.data)
			return cp, "MISS", nil
		case <-ctx.Done():
			return nil, "MISS", ctx.Err()
		}
	}
	call := &inflightFrame{done: make(chan struct{})}
	w.inflightFrames[mapped] = call
	w.mu.Unlock()

	jpegBytes, fetchErr := w.fetchJPEG(w.rootCtx, mapped)
	w.mu.Lock()
	delete(w.inflightFrames, mapped)
	if fetchErr == nil {
		w.frames[mapped] = frameEntry{data: jpegBytes, fetchedAt: time.Now()}
	}
	w.mu.Unlock()
	call.data = jpegBytes
	call.err = fetchErr
	close(call.done)

	if fetchErr != nil {
		if len(staleFallback) > 0 {
			w.logger.Debug("serving stale cached frame after upstream error", "stream", mapped, "err", fetchErr)
			return staleFallback, "STALE", nil
		}
		return nil, "MISS", fetchErr
	}
	cp := make([]byte, len(jpegBytes))
	copy(cp, jpegBytes)
	return cp, "MISS", nil
}

// ProxyWebRTC validates stream, maps `nest_*` -> `nest_*_raw` (and downgrades HEVC HD streams to
// H.264 sub-streams when legacy clients omit H265/90000), forwards the WHEP SDP offer
// to go2rtc `/api/webrtc?src=<mapped>`, and only starts a 90s Nest pre-warm AFTER a 2xx handshake
// (setting a 60s 429 cooldown on rate-limit errors or 10m failure cooldown on other errors).
func (w *Warmer) ProxyWebRTC(ctx context.Context, stream, contentType string, offerBody []byte) (int, string, []byte, error) {
	if !IsValidStreamName(stream) {
		return http.StatusBadRequest, "text/plain", nil, fmt.Errorf("invalid stream name %q", stream)
	}
	mapped := MapWebRTCStreamForOffer(stream, offerBody)
	if ctx == nil {
		ctx = w.rootCtx
	}
	if strings.HasPrefix(mapped, "nest_") && w.isRateLimited(mapped) {
		return http.StatusTooManyRequests, "text/plain", []byte("Nest SDM 429 cooldown active"), nil
	}
	if strings.TrimSpace(contentType) == "" {
		contentType = "application/sdp"
	}

	targetURL := fmt.Sprintf("%s/api/webrtc?src=%s", w.apiBase, url.QueryEscape(mapped))
	upstreamTimeout := 8 * time.Second
	if strings.HasPrefix(mapped, "nest_") {
		upstreamTimeout = DefaultNestWHEPTimeout
	}
	reqCtx, cancel := context.WithTimeout(ctx, upstreamTimeout)
	defer cancel()

	req, err := http.NewRequestWithContext(reqCtx, http.MethodPost, targetURL, bytes.NewReader(offerBody))
	if err != nil {
		return http.StatusBadGateway, "text/plain", nil, err
	}
	req.Header.Set("Content-Type", contentType)

	resp, err := w.webrtcClient.Do(req)
	if err != nil {
		if strings.HasPrefix(mapped, "nest_") && !errors.Is(err, context.Canceled) {
			if errors.Is(err, context.DeadlineExceeded) {
				w.recordCooldown(mapped, DefaultTransientCooldown)
			} else {
				w.recordPrewarmFailure(mapped)
			}
		}
		return http.StatusBadGateway, "text/plain", nil, err
	}
	defer resp.Body.Close()

	respBody, err := io.ReadAll(io.LimitReader(resp.Body, 256*1024))
	if err != nil {
		return http.StatusBadGateway, "text/plain", nil, err
	}
	if strings.HasPrefix(mapped, "nest_") {
		if resp.StatusCode >= 200 && resp.StatusCode < 300 {
			_, _ = w.Prewarm(mapped, DefaultPrewarmTTL)
		} else if isRateLimitResponse(resp.StatusCode, respBody) {
			w.recordRateLimit(mapped, DefaultRateLimitCooldown)
		} else if resp.StatusCode >= 400 {
			w.recordPrewarmFailure(mapped)
		}
	}
	respCT := resp.Header.Get("Content-Type")
	if respCT == "" {
		respCT = "application/sdp"
	}
	return resp.StatusCode, respCT, respBody, nil
}

func isRateLimitResponse(status int, body []byte) bool {
	if status == http.StatusTooManyRequests {
		return true
	}
	if status < 400 || len(body) == 0 {
		return false
	}
	upper := strings.ToUpper(string(body))
	return strings.Contains(upper, "429") ||
		strings.Contains(upper, "RESOURCE_EXHAUSTED") ||
		strings.Contains(upper, "TOO MANY REQUESTS")
}

func (w *Warmer) isRateLimited(stream string) bool {
	now := time.Now()
	w.mu.RLock()
	until, ok := w.rateLimitUntil[stream]
	w.mu.RUnlock()
	return ok && now.Before(until)
}

func (w *Warmer) recordRateLimit(stream string, d time.Duration) {
	if d <= 0 {
		return
	}
	w.mu.Lock()
	if w.rateLimitUntil == nil {
		w.rateLimitUntil = make(map[string]time.Time)
	}
	w.rateLimitUntil[stream] = time.Now().Add(d)
	w.cooldownUntil[stream] = time.Now().Add(d)
	existing := w.workers[stream]
	w.mu.Unlock()
	if existing != nil && !existing.persistent {
		existing.cancel()
	}
}

func (w *Warmer) recordPrewarmFailure(stream string) {
	w.recordCooldown(stream, DefaultFailCooldown)
}

func (w *Warmer) recordCooldown(stream string, d time.Duration) {
	if d <= 0 {
		return
	}
	w.mu.Lock()
	w.cooldownUntil[stream] = time.Now().Add(d)
	existing := w.workers[stream]
	w.mu.Unlock()
	if existing != nil && !existing.persistent {
		existing.cancel()
	}
}

func (w *Warmer) warmSingleFrame(ctx context.Context, stream string) {
	jpg, err := w.fetchJPEG(ctx, stream)
	if err != nil {
		return
	}
	w.mu.Lock()
	w.frames[stream] = frameEntry{data: jpg, fetchedAt: time.Now()}
	w.mu.Unlock()
}

func (w *Warmer) fetchJPEG(ctx context.Context, stream string) ([]byte, error) {
	timeout := 2500 * time.Millisecond
	if strings.HasPrefix(stream, "nest_") {
		timeout = DefaultNestFrameTimeout
	} else if strings.HasSuffix(stream, "_hd") || strings.HasSuffix(stream, "_4k") {
		timeout = 4000 * time.Millisecond
	}
	reqCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()

	targetURL := fmt.Sprintf("%s/api/frame.jpeg?src=%s", w.apiBase, url.QueryEscape(stream))
	req, err := http.NewRequestWithContext(reqCtx, http.MethodGet, targetURL, nil)
	if err != nil {
		return nil, err
	}
	resp, err := w.frameClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()

	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		errBody, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
		if strings.HasPrefix(stream, "nest_") && isRateLimitResponse(resp.StatusCode, errBody) {
			w.recordRateLimit(stream, DefaultRateLimitCooldown)
			return nil, fmt.Errorf("%w: HTTP %d", ErrRateLimited, resp.StatusCode)
		}
		return nil, fmt.Errorf("go2rtc frame HTTP %d", resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 2<<20))
	if err != nil {
		return nil, err
	}
	if !IsValidJPEG(body) {
		return nil, errors.New("invalid jpeg SOI/EOI markers")
	}
	return body, nil
}

func (w *Warmer) refreshTargetStreams() []string {
	seen := make(map[string]struct{}, len(w.persistentStreams)+4)
	out := make([]string, 0, len(w.persistentStreams)+4)
	for _, s := range w.persistentStreams {
		mapped := resolveFrameCacheStream(s)
		if _, ok := seen[mapped]; !ok {
			seen[mapped] = struct{}{}
			out = append(out, mapped)
		}
	}

	var dyn []string
	w.mu.RLock()
	for name, wk := range w.workers {
		if wk.warm && !wk.persistent {
			if _, ok := seen[name]; !ok {
				seen[name] = struct{}{}
				dyn = append(dyn, name)
			}
		}
	}
	w.mu.RUnlock()
	sort.Strings(dyn)
	return append(out, dyn...)
}

func (w *Warmer) runFrameRefresher() {
	idx := 0
	ticker := time.NewTicker(w.frameInterval)
	defer ticker.Stop()

	// Kick first refresh promptly after startup when awake.
	initialTargets := w.refreshTargetStreams()
	for i := 0; i < len(initialTargets); i++ {
		if w.rootCtx.Err() != nil {
			return
		}
		if w.anyTVAwake != nil && !w.anyTVAwake() {
			break
		}
		stream := initialTargets[i]
		if jpg, err := w.fetchJPEG(w.rootCtx, stream); err == nil {
			w.mu.Lock()
			w.frames[stream] = frameEntry{data: jpg, fetchedAt: time.Now()}
			w.mu.Unlock()
		}
	}

	for {
		select {
		case <-w.rootCtx.Done():
			return
		case <-ticker.C:
			if w.anyTVAwake != nil && !w.anyTVAwake() {
				continue
			}
			targets := w.refreshTargetStreams()
			if len(targets) == 0 {
				continue
			}
			stream := targets[idx%len(targets)]
			idx++
			jpg, err := w.fetchJPEG(w.rootCtx, stream)
			if err == nil {
				w.mu.Lock()
				w.frames[stream] = frameEntry{data: jpg, fetchedAt: time.Now()}
				w.mu.Unlock()
			}
		}
	}
}

func (w *Warmer) startWorker(stream string, persistent bool, expiresAt time.Time) bool {
	wCtx, cancel := context.WithCancel(w.rootCtx)
	wk := &streamWorker{
		stream:     stream,
		persistent: persistent,
		expiresAt:  expiresAt,
		cancel:     cancel,
	}
	w.mu.Lock()
	if existing, ok := w.workers[stream]; ok {
		w.mu.Unlock()
		cancel()
		if !existing.persistent && expiresAt.After(existing.expiresAt) {
			w.mu.Lock()
			existing.expiresAt = expiresAt
			w.mu.Unlock()
		}
		return false
	}
	w.workers[stream] = wk
	w.mu.Unlock()

	go w.runWorkerLoop(wCtx, wk)
	return true
}

func (w *Warmer) setWarm(stream string, warm bool) {
	w.mu.Lock()
	if wk, ok := w.workers[stream]; ok {
		wk.warm = warm
	}
	w.mu.Unlock()
}

func (w *Warmer) isExpired(wk *streamWorker) bool {
	if wk.persistent {
		return false
	}
	w.mu.RLock()
	exp := wk.expiresAt
	w.mu.RUnlock()
	return !exp.IsZero() && time.Now().After(exp)
}

func (w *Warmer) remainingTTL(wk *streamWorker) time.Duration {
	if wk.persistent {
		return 0
	}
	w.mu.RLock()
	exp := wk.expiresAt
	w.mu.RUnlock()
	if exp.IsZero() {
		return 0
	}
	rem := time.Until(exp)
	if rem < time.Millisecond {
		return time.Millisecond
	}
	return rem
}

func (w *Warmer) runWorkerLoop(ctx context.Context, wk *streamWorker) {
	defer func() {
		wk.cancel()
		w.mu.Lock()
		if cur, ok := w.workers[wk.stream]; ok && cur == wk {
			delete(w.workers, wk.stream)
		}
		w.mu.Unlock()
	}()

	backoff := 2 * time.Second
	failures := 0

	for {
		if ctx.Err() != nil || w.isExpired(wk) {
			return
		}

		sessCtx, sessCancel := context.WithCancel(ctx)
		var ttlWatch *time.Timer
		if !wk.persistent {
			go func() {
				for {
					rem := w.remainingTTL(wk)
					ttlWatch = time.NewTimer(rem)
					select {
					case <-sessCtx.Done():
						ttlWatch.Stop()
						return
					case <-ttlWatch.C:
						if w.isExpired(wk) {
							sessCancel()
							return
						}
					}
				}
			}()
		}

		gotRTP, err := w.runOneRTSPSession(sessCtx, wk)
		sessCancel()
		w.setWarm(wk.stream, false)

		if ctx.Err() != nil || w.isExpired(wk) {
			return
		}
		if gotRTP {
			backoff = 2 * time.Second
			failures = 0
		} else {
			failures++
		}

		if err != nil {
			if !wk.persistent {
				if !gotRTP {
					cooldown := DefaultFailCooldown
					cooldownLabel := "10m"
					if strings.Contains(err.Error(), "i/o timeout") || errors.Is(err, context.DeadlineExceeded) {
						cooldown = DefaultTransientCooldown
						cooldownLabel = "45s"
					}
					w.mu.Lock()
					w.cooldownUntil[wk.stream] = time.Now().Add(cooldown)
					w.mu.Unlock()
					w.logger.Info("dynamic prewarm cooling down after failed attempt",
						"stream", wk.stream, "cooldown", cooldownLabel, "err", err)
				}
				return
			}
			w.logger.Debug("rtsp warmer session ended, reconnecting",
				"stream", wk.stream, "got_rtp", gotRTP, "backoff", backoff, "err", err)
		} else if !wk.persistent {
			return
		}

		timer := time.NewTimer(backoff)
		select {
		case <-ctx.Done():
			timer.Stop()
			return
		case <-timer.C:
		}

		if !gotRTP {
			backoff = minDuration(backoff*2, 15*time.Second)
		} else {
			backoff = 2 * time.Second
		}
	}
}

type rtspStatusError struct {
	method string
	status int
	reason string
}

func (e *rtspStatusError) Error() string {
	return fmt.Sprintf("RTSP %s %d %s", e.method, e.status, e.reason)
}

func (w *Warmer) runOneRTSPSession(ctx context.Context, wk *streamWorker) (bool, error) {
	dialer := net.Dialer{Timeout: 5 * time.Second}
	conn, err := dialer.DialContext(ctx, "tcp", w.rtspAddr)
	if err != nil {
		return false, err
	}
	defer conn.Close()

	stopWatch := context.AfterFunc(ctx, func() {
		_ = conn.SetDeadline(time.Now())
	})
	defer stopWatch()

	var writeMu sync.Mutex
	sendReq := func(method, uri string, cseq int, extraHeaders map[string]string) error {
		var sb strings.Builder
		sb.WriteString(method)
		sb.WriteByte(' ')
		sb.WriteString(uri)
		sb.WriteString(" RTSP/1.0\r\nCSeq: ")
		sb.WriteString(strconv.Itoa(cseq))
		sb.WriteString("\r\nUser-Agent: kjm-Quickbars-Warmer\r\n")
		for k, v := range extraHeaders {
			sb.WriteString(k)
			sb.WriteString(": ")
			sb.WriteString(v)
			sb.WriteString("\r\n")
		}
		sb.WriteString("\r\n")
		writeMu.Lock()
		defer writeMu.Unlock()
		_ = conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
		_, err := io.WriteString(conn, sb.String())
		return err
	}

	br := bufio.NewReaderSize(conn, 64*1024)
	streamBase := fmt.Sprintf("rtsp://%s/%s", w.rtspAddr, wk.stream)
	describeURI := streamBase + "?video"

	describeTimeout := 8 * time.Second
	setupTimeout := 8 * time.Second
	if !wk.persistent {
		describeTimeout = DefaultNestWHEPTimeout
		setupTimeout = 10 * time.Second
	}
	_ = conn.SetReadDeadline(time.Now().Add(describeTimeout))
	if err := sendReq("DESCRIBE", describeURI, 1, map[string]string{"Accept": "application/sdp"}); err != nil {
		return false, err
	}
	status, reason, _, sdpBody, err := readRTSPResponse(br)
	if err != nil {
		return false, err
	}
	if status < 200 || status >= 300 {
		return false, &rtspStatusError{method: "DESCRIBE", status: status, reason: reason}
	}

	ctrl := extractSDPControl(sdpBody)
	setupURI := resolveControlURI(streamBase, ctrl)

	_ = conn.SetReadDeadline(time.Now().Add(setupTimeout))
	if err := sendReq("SETUP", setupURI, 2, map[string]string{
		"Transport": "RTP/AVP/TCP;unicast;interleaved=0-1",
	}); err != nil {
		return false, err
	}
	status, reason, headers, _, err := readRTSPResponse(br)
	if err != nil {
		return false, err
	}
	if status < 200 || status >= 300 {
		return false, &rtspStatusError{method: "SETUP", status: status, reason: reason}
	}
	sessionID := strings.TrimSpace(strings.SplitN(headers["session"], ";", 2)[0])

	playHeaders := map[string]string{"Range": "npt=0.000-"}
	if sessionID != "" {
		playHeaders["Session"] = sessionID
	}
	_ = conn.SetReadDeadline(time.Now().Add(setupTimeout))
	if err := sendReq("PLAY", streamBase, 3, playHeaders); err != nil {
		return false, err
	}
	status, reason, _, _, err = readRTSPResponse(br)
	if err != nil {
		return false, err
	}
	if status < 200 || status >= 300 {
		return false, &rtspStatusError{method: "PLAY", status: status, reason: reason}
	}

	defer func() {
		tdHeaders := map[string]string{}
		if sessionID != "" {
			tdHeaders["Session"] = sessionID
		}
		writeMu.Lock()
		_ = conn.SetWriteDeadline(time.Now().Add(400 * time.Millisecond))
		var sb strings.Builder
		sb.WriteString("TEARDOWN ")
		sb.WriteString(streamBase)
		sb.WriteString(" RTSP/1.0\r\nCSeq: 9999\r\n")
		for k, v := range tdHeaders {
			sb.WriteString(k + ": " + v + "\r\n")
		}
		sb.WriteString("\r\n")
		_, _ = io.WriteString(conn, sb.String())
		writeMu.Unlock()
	}()

	// Periodic OPTIONS keepalive while stream is active.
	kaCtx, kaCancel := context.WithCancel(ctx)
	defer kaCancel()
	go func() {
		ticker := time.NewTicker(DefaultOPTIONSKeepalv)
		defer ticker.Stop()
		cseq := 4
		for {
			select {
			case <-kaCtx.Done():
				return
			case <-ticker.C:
				h := map[string]string{}
				if sessionID != "" {
					h["Session"] = sessionID
				}
				if err := sendReq("OPTIONS", streamBase, cseq, h); err != nil {
					_ = conn.Close()
					return
				}
				cseq++
			}
		}
	}()

	// Read interleaved TCP RTP packets ($) and ignore asynchronous RTSP OPTIONS responses.
	gotRTP := false
	for {
		_ = conn.SetReadDeadline(time.Now().Add(DefaultRTSPReadDead))
		firstByte, err := br.ReadByte()
		if err != nil {
			if ctx.Err() != nil {
				return gotRTP, nil
			}
			return gotRTP, err
		}
		switch firstByte {
		case '$':
			var hdr [3]byte
			if _, err := io.ReadFull(br, hdr[:]); err != nil {
				return gotRTP, err
			}
			pktLen := int(binary.BigEndian.Uint16(hdr[1:3]))
			if pktLen > 0 {
				if _, err := io.CopyN(io.Discard, br, int64(pktLen)); err != nil {
					return gotRTP, err
				}
			}
			if !gotRTP {
				gotRTP = true
				w.setWarm(wk.stream, true)
				if !wk.persistent {
					go w.warmSingleFrame(ctx, wk.stream)
				}
			}
		case '\r', '\n':
			continue
		default:
			if err := br.UnreadByte(); err != nil {
				return gotRTP, err
			}
			_, _, _, _, err := readRTSPResponse(br)
			if err != nil {
				return gotRTP, err
			}
		}
	}
}

func readRTSPResponse(br *bufio.Reader) (int, string, map[string]string, []byte, error) {
	// Skip any early interleaved RTP frames arriving before a queued RTSP reply.
	for {
		b, err := br.ReadByte()
		if err != nil {
			return 0, "", nil, nil, err
		}
		if b == '$' {
			var hdr [3]byte
			if _, err := io.ReadFull(br, hdr[:]); err != nil {
				return 0, "", nil, nil, err
			}
			pktLen := int(binary.BigEndian.Uint16(hdr[1:3]))
			if pktLen > 0 {
				if _, err := io.CopyN(io.Discard, br, int64(pktLen)); err != nil {
					return 0, "", nil, nil, err
				}
			}
			continue
		}
		if b == '\r' || b == '\n' {
			continue
		}
		if err := br.UnreadByte(); err != nil {
			return 0, "", nil, nil, err
		}
		break
	}

	statusLine, err := br.ReadString('\n')
	if err != nil {
		return 0, "", nil, nil, err
	}
	statusLine = strings.TrimRight(statusLine, "\r\n")
	parts := strings.SplitN(statusLine, " ", 3)
	if len(parts) < 2 {
		return 0, "", nil, nil, fmt.Errorf("malformed RTSP status line: %q", statusLine)
	}
	code, err := strconv.Atoi(strings.TrimSpace(parts[1]))
	if err != nil {
		return 0, "", nil, nil, fmt.Errorf("invalid RTSP status code in %q: %w", statusLine, err)
	}
	reason := ""
	if len(parts) == 3 {
		reason = parts[2]
	}

	headers := make(map[string]string)
	for {
		line, err := br.ReadString('\n')
		if err != nil {
			return 0, "", nil, nil, err
		}
		trimmed := strings.TrimRight(line, "\r\n")
		if trimmed == "" {
			break
		}
		if k, v, ok := strings.Cut(trimmed, ":"); ok {
			headers[strings.ToLower(strings.TrimSpace(k))] = strings.TrimSpace(v)
		}
	}

	var body []byte
	if clStr, ok := headers["content-length"]; ok {
		if cl, err := strconv.Atoi(clStr); err == nil && cl > 0 {
			if cl > 1<<20 {
				return 0, "", nil, nil, fmt.Errorf("RTSP content-length too large: %d", cl)
			}
			body = make([]byte, cl)
			if _, err := io.ReadFull(br, body); err != nil {
				return 0, "", nil, nil, err
			}
		}
	}
	return code, reason, headers, body, nil
}

func extractSDPControl(sdp []byte) string {
	if len(sdp) == 0 {
		return "trackID=0"
	}
	lines := strings.Split(string(sdp), "\n")
	inVideo := false
	fallbackMediaCtrl := ""
	for _, raw := range lines {
		line := strings.TrimSpace(raw)
		if strings.HasPrefix(line, "m=") {
			inVideo = strings.HasPrefix(line, "m=video")
			continue
		}
		if strings.HasPrefix(line, "a=control:") {
			ctrl := strings.TrimSpace(strings.TrimPrefix(line, "a=control:"))
			if ctrl == "" || ctrl == "*" {
				continue
			}
			if inVideo {
				return ctrl
			}
			if fallbackMediaCtrl == "" {
				fallbackMediaCtrl = ctrl
			}
		}
	}
	if fallbackMediaCtrl != "" {
		return fallbackMediaCtrl
	}
	return "trackID=0"
}

func resolveControlURI(streamBase, ctrl string) string {
	ctrl = strings.TrimSpace(ctrl)
	if ctrl == "" || ctrl == "*" {
		return streamBase + "/trackID=0"
	}
	if strings.HasPrefix(strings.ToLower(ctrl), "rtsp://") {
		if q := strings.IndexByte(ctrl, '?'); q >= 0 {
			ctrl = ctrl[:q]
		}
		return ctrl
	}
	if q := strings.IndexByte(ctrl, '?'); q >= 0 {
		ctrl = ctrl[:q]
	}
	return strings.TrimRight(streamBase, "/") + "/" + strings.TrimPrefix(ctrl, "/")
}

func minDuration(a, b time.Duration) time.Duration {
	if a < b {
		return a
	}
	return b
}
