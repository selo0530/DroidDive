package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"strconv"
	"time"
)

// Phase 2 & 3 MCP tool handlers and direct streaming HTTP endpoints for DroidDive.

func visionFrameContent(raw json.RawMessage) (image, meta map[string]any, unchanged bool) {
	var frame map[string]any
	if json.Unmarshal(raw, &frame) != nil || frame["error_code"] != nil {
		return nil, nil, false
	}
	if u, _ := frame["unchanged"].(bool); u {
		return nil, frame, true
	}
	data, _ := frame["base64"].(string)
	if data == "" {
		return nil, nil, false
	}
	mime, _ := frame["mime_type"].(string)
	if mime == "" {
		mime = "image/jpeg"
	}
	image = map[string]any{"type": "image", "data": data, "mimeType": mime}
	meta = map[string]any{}
	for _, k := range []string{
		"frame_id", "base_frame_id", "screenshot_id",
		"screen_width", "screen_height", "image_width", "image_height",
		"rotation", "package", "scene_rev", "capture_source",
		"delta_mode", "is_keyframe", "unchanged",
		"patch_x", "patch_y", "patch_width", "patch_height",
		"dirty_tiles", "total_tiles", "changed_ratio", "dirty_rects",
		"bytes", "grid", "grid_step",
	} {
		if v, ok := frame[k]; ok {
			meta[k] = v
		}
	}
	if dm, _ := meta["delta_mode"].(string); dm == "dirty_region" {
		meta["note"] = "Changed-region JPEG patch only. To tap inside this patch in full-image coordinates, add (patch_x, patch_y) to the local pixel position, then pass coord_space:'screenshot' and screenshot_id."
	} else {
		meta["note"] = "Full-frame keyframe JPEG. Pass this frame_id as base_frame_id on the next vision_frame(mode:'delta') call to receive changed-region patches only."
	}
	return image, meta, false
}

// POST /dive/act — Ultra-low-latency direct JSON micro-action batch (Phase 2 fast path).
func (a *App) handleDiveAct(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"error": "method_not_allowed"})
		return
	}
	caller, ok := a.authenticateBearer(r)
	if !ok {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "unauthorized"})
		return
	}
	if a.isPaused() {
		writeJSON(w, http.StatusConflict, map[string]any{"error_code": "paused", "error": pausedMessage})
		return
	}
	var body map[string]any
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 256<<10)).Decode(&body); err != nil || body == nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error_code": "invalid_args", "error": "Invalid JSON body."})
		return
	}
	ctx, untrack := a.trackRun(r.Context(), caller.ClientID)
	defer untrack()

	var ttl int64
	if a.lease != nil {
		release, hold, conflict := a.lease.acquire(caller, "act", screenControl)
		if conflict != nil {
			writeJSON(w, http.StatusConflict, map[string]any{"error_code": "busy", "error": formatConflictMessage(conflict)})
			return
		}
		defer release()
		ttl = hold.Milliseconds()
	}
	res, err := a.callPhoneRPCWithMeta(ctx, "dive_act", body, caller, ttl)
	if err != nil {
		writeJSON(w, http.StatusBadGateway, map[string]any{"error_code": "bridge_error", "error": err.Error()})
		return
	}
	setCORS(w)
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(res)
}

// GET /dive/events — Persistent Phase 2 event-driven Accessibility UI delta push stream (SSE or NDJSON).
func (a *App) handleDiveEvents(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"error": "method_not_allowed"})
		return
	}
	caller, ok := a.authenticateBearer(r)
	if !ok {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "unauthorized"})
		return
	}
	sse := r.URL.Query().Get("format") != "ndjson"
	sinceRev, _ := strconv.ParseInt(r.URL.Query().Get("since_rev"), 10, 64)
	maxNodes := 80
	if n, err := strconv.Atoi(r.URL.Query().Get("max_nodes")); err == nil && n >= 10 && n <= 300 {
		maxNodes = n
	}

	setCORS(w)
	w.Header().Set("Cache-Control", "no-store")
	if sse {
		w.Header().Set("Content-Type", "text/event-stream; charset=utf-8")
	} else {
		w.Header().Set("Content-Type", "application/x-ndjson; charset=utf-8")
	}
	flusher, _ := w.(http.Flusher)

	ctx, untrack := a.trackRun(r.Context(), caller.ClientID)
	defer untrack()

	for {
		if ctx.Err() != nil || a.isPaused() || a.callerRevoked(caller) {
			return
		}
		params := map[string]any{
			"since_rev":    sinceRev,
			"timeout_ms":   5000,
			"max_nodes":    maxNodes,
			"include_tree": true,
		}
		raw, err := a.callPhoneRPCWithMeta(ctx, "dive_delta", params, caller, 0)
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			time.Sleep(300 * time.Millisecond)
			continue
		}
		var parsed struct {
			Changed  bool  `json:"changed"`
			SceneRev int64 `json:"scene_rev"`
		}
		_ = json.Unmarshal(raw, &parsed)
		if parsed.SceneRev > sinceRev {
			sinceRev = parsed.SceneRev
		}
		if parsed.Changed || sinceRev == 0 {
			if sse {
				_, _ = fmt.Fprintf(w, "event: delta\ndata: %s\n\n", raw)
			} else {
				_, _ = w.Write(raw)
				_, _ = w.Write([]byte("\n"))
			}
			if flusher != nil {
				flusher.Flush()
			}
		} else if sse {
			_, _ = w.Write([]byte(": keepalive\n\n"))
			if flusher != nil {
				flusher.Flush()
			}
		}
	}
}

// GET /dive/vision/stream — Persistent Phase 3 changed-region dirty-rect NDJSON stream.
func (a *App) handleDiveVisionStream(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"error": "method_not_allowed"})
		return
	}
	caller, ok := a.authenticateBearer(r)
	if !ok {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "unauthorized"})
		return
	}
	fps := 8
	if v, err := strconv.Atoi(r.URL.Query().Get("fps")); err == nil && v >= 1 && v <= 30 {
		fps = v
	}
	maxWidth := 540
	if v, err := strconv.Atoi(r.URL.Query().Get("max_width")); err == nil && v >= 240 && v <= 1080 {
		maxWidth = v
	}
	quality := 60
	if v, err := strconv.Atoi(r.URL.Query().Get("quality")); err == nil && v >= 30 && v <= 95 {
		quality = v
	}

	setCORS(w)
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Content-Type", "application/x-ndjson; charset=utf-8")
	flusher, _ := w.(http.Flusher)

	ctx, untrack := a.trackRun(r.Context(), caller.ClientID)
	defer untrack()

	interval := time.Second / time.Duration(fps)
	baseFrameID := ""
	for {
		started := time.Now()
		if ctx.Err() != nil || a.isPaused() || a.callerRevoked(caller) {
			return
		}
		mode := "delta"
		if baseFrameID == "" {
			mode = "full"
		}
		params := map[string]any{
			"mode":          mode,
			"base_frame_id": baseFrameID,
			"max_width":     maxWidth,
			"quality":       quality,
		}
		raw, err := a.callPhoneRPCWithMeta(ctx, "vision_frame", params, caller, 0)
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			time.Sleep(250 * time.Millisecond)
			continue
		}
		var meta struct {
			Unchanged bool   `json:"unchanged"`
			FrameID   string `json:"frame_id"`
			Source    string `json:"capture_source"`
		}
		_ = json.Unmarshal(raw, &meta)
		if meta.FrameID != "" {
			baseFrameID = meta.FrameID
		}
		if !meta.Unchanged {
			if _, err := w.Write(raw); err != nil {
				return
			}
			if _, err := w.Write([]byte("\n")); err != nil {
				return
			}
			if flusher != nil {
				flusher.Flush()
			}
		}
		wait := interval - time.Since(started)
		if meta.Source == "accessibility_3fps" && wait < 335*time.Millisecond-time.Since(started) {
			wait = 335*time.Millisecond - time.Since(started)
		}
		if wait > 0 {
			select {
			case <-ctx.Done():
				return
			case <-time.After(wait):
			}
		}
	}
}
