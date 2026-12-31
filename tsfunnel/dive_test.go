package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"strings"
	"testing"
)

func TestDivePhase2ActAndDeltaTools(t *testing.T) {
	var lastAction string
	var lastParams map[string]any
	app := newBridgeApp(t, func(req bridgeRequest) any {
		lastAction = req.Action
		lastParams = req.Params
		switch req.Action {
		case "dive_act":
			return map[string]any{
				"ok":           true,
				"outcome":      "sent",
				"scene_rev":    43,
				"executed_ops": 2,
				"mutating_ops": 2,
				"elapsed_ms":   48,
			}
		case "dive_delta":
			return map[string]any{
				"ok":                true,
				"changed":           true,
				"scene_rev":         44,
				"diff_mode":         "incremental",
				"added_lines":       []string{"[1] Button \"Send\""},
				"removed_lines":     []string{},
				"recommended_phase": "phase2",
			}
		default:
			return map[string]any{"ok": true}
		}
	})
	ctx := withCaller(context.Background(), fullCaller)

	// 1. Phase 2 act tool dispatches to dive_act
	text, failed := callTool(t, app, ctx, "act", map[string]any{
		"mode":      "turbo",
		"scene_rev": 42,
		"ops": []any{
			map[string]any{"op": "click", "text": "Search"},
			map[string]any{"op": "type", "text": "DroidDive", "submit": true},
		},
	})
	if failed {
		t.Fatalf("act failed: %s", text)
	}
	if lastAction != "dive_act" {
		t.Fatalf("action = %q, want dive_act", lastAction)
	}
	if lastParams["mode"] != "turbo" {
		t.Fatalf("mode = %v, want turbo", lastParams["mode"])
	}
	out := decode(t, text)
	if out["outcome"] != "sent" || out["scene_rev"] != float64(43) {
		t.Fatalf("unexpected act output: %v", out)
	}

	// 2. Phase 2 dive_delta dispatches to dive_delta
	text, failed = callTool(t, app, ctx, "dive_delta", map[string]any{
		"since_rev":  43,
		"timeout_ms": 1000,
	})
	if failed {
		t.Fatalf("dive_delta failed: %s", text)
	}
	if lastAction != "dive_delta" {
		t.Fatalf("action = %q, want dive_delta", lastAction)
	}
	delta := decode(t, text)
	if delta["recommended_phase"] != "phase2" || delta["diff_mode"] != "incremental" {
		t.Fatalf("unexpected dive_delta output: %v", delta)
	}
}

func TestDivePhase3VisionFrameDeltaAndUnchanged(t *testing.T) {
	fakeJpeg := base64.StdEncoding.EncodeToString([]byte{0xFF, 0xD8, 0xFF, 0xD9})
	callNum := 0
	app := newBridgeApp(t, func(req bridgeRequest) any {
		if req.Action != "vision_frame" {
			return map[string]any{"ok": true}
		}
		callNum++
		if callNum == 1 {
			return map[string]any{
				"ok":            true,
				"delta_mode":    "dirty_region",
				"is_keyframe":   false,
				"unchanged":     false,
				"frame_id":      "f-2",
				"base_frame_id": "f-1",
				"image_width":   540,
				"image_height":  1200,
				"patch_x":       64,
				"patch_y":       128,
				"patch_width":   192,
				"patch_height":  192,
				"changed_ratio": 0.04,
				"mime_type":     "image/jpeg",
				"base64":        fakeJpeg,
			}
		}
		return map[string]any{
			"ok":            true,
			"mode":          "unchanged",
			"unchanged":     true,
			"frame_id":      "f-2",
			"base_frame_id": "f-2",
		}
	})
	ctx := withCaller(context.Background(), fullCaller)

	// 1. Dirty crop returns image + JSON metadata content blocks
	resp := app.handleRPC(ctx, map[string]any{
		"jsonrpc": "2.0",
		"id":      1,
		"method":  "tools/call",
		"params": map[string]any{
			"name":      "vision_frame",
			"arguments": map[string]any{"mode": "delta", "base_frame_id": "f-1"},
		},
	})
	res := resp["result"].(map[string]any)
	if res["isError"] == true {
		t.Fatalf("vision_frame dirty_crop returned error: %v", res)
	}
	content := res["content"].([]map[string]any)
	if len(content) != 2 {
		t.Fatalf("expected 2 content blocks (image + metadata), got %d: %v", len(content), content)
	}
	if content[0]["type"] != "image" || content[0]["mimeType"] != "image/jpeg" {
		t.Fatalf("expected first block image/jpeg, got %v", content[0])
	}

	// 2. Unchanged frame returns zero image bytes (1 text block only)
	resp2 := app.handleRPC(ctx, map[string]any{
		"jsonrpc": "2.0",
		"id":      2,
		"method":  "tools/call",
		"params": map[string]any{
			"name":      "vision_frame",
			"arguments": map[string]any{"mode": "delta", "base_frame_id": "f-2"},
		},
	})
	res2 := resp2["result"].(map[string]any)
	content2 := res2["content"].([]map[string]any)
	if len(content2) != 1 || content2[0]["type"] != "text" {
		t.Fatalf("expected unchanged frame to return 1 text block (0 image bytes), got %v", content2)
	}
	var meta map[string]any
	if err := json.Unmarshal([]byte(content2[0]["text"].(string)), &meta); err != nil {
		t.Fatal(err)
	}
	if meta["unchanged"] != true {
		t.Fatalf("expected unchanged=true, got %v", meta)
	}
}

func TestDiveHTTPRoutesRequireAuth(t *testing.T) {
	_, _, srv := newTestApp(t)
	for _, tc := range []struct {
		method string
		path   string
	}{
		{http.MethodPost, "/dive/act"},
		{http.MethodGet, "/dive/events"},
		{http.MethodGet, "/dive/vision/stream"},
		{http.MethodPost, "/dive/rtc"},
	} {
		req, _ := http.NewRequest(tc.method, srv.URL+tc.path, strings.NewReader(`{}`))
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatalf("%s %s: %v", tc.method, tc.path, err)
		}
		resp.Body.Close()
		if resp.StatusCode != http.StatusUnauthorized {
			t.Errorf("%s %s unauthenticated status = %d, want 401", tc.method, tc.path, resp.StatusCode)
		}
	}
}
