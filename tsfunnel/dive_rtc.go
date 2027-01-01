package main

import (
	"bufio"
	"context"
	"encoding/binary"
	"encoding/json"
	"io"
	"log"
	"net"
	"net/http"
	"runtime"
	"time"

	"github.com/pion/ice/v4"
	"github.com/pion/logging"
	"github.com/pion/webrtc/v4"
	"github.com/pion/webrtc/v4/pkg/media"
)

const h264LoopbackAddr = "127.0.0.1:18889"

// POST /dive/rtc — Phase 3 Full-Duplex Pion WebRTC endpoint for real-time AI agents.
// Accepts an SDP offer (JSON: {"sdp":"...","video":true,"events":true}) with Bearer OAuth,
// returns an SDP answer with:
//   - Optional H.264 VideoTrack fed zero-transcode from Android hardware MediaCodec (127.0.0.1:18789)
//   - "dive" DataChannel pushing Phase 2 Accessibility UI deltas and receiving turbo "act" commands
func (a *App) handleDiveRTC(w http.ResponseWriter, r *http.Request) {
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
	var req struct {
		SDP    string `json:"sdp"`
		Video  bool   `json:"video"`
		Events bool   `json:"events"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64<<10)).Decode(&req); err != nil || req.SDP == "" {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error_code": "invalid_args", "error": "Missing SDP offer."})
		return
	}

	me := &webrtc.MediaEngine{}
	if err := me.RegisterCodec(webrtc.RTPCodecParameters{
		RTPCodecCapability: webrtc.RTPCodecCapability{
			MimeType:    webrtc.MimeTypeH264,
			ClockRate:   90000,
			SDPFmtpLine: "level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f",
		},
		PayloadType: 96,
	}, webrtc.RTPCodecTypeVideo); err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]any{"error": "codec_init_failed"})
		return
	}

	se := webrtc.SettingEngine{LoggerFactory: &logging.DefaultLoggerFactory{Writer: io.Discard}}
	se.SetNetworkTypes([]webrtc.NetworkType{webrtc.NetworkTypeUDP4, webrtc.NetworkTypeUDP6})
	se.SetICEMulticastDNSMode(ice.MulticastDNSModeDisabled)
	se.SetSTUNGatherTimeout(900 * time.Millisecond)
	se.SetICETimeouts(5*time.Second, 10*time.Second, 2*time.Second)
	if runtime.GOOS == "android" {
		network := &takeNet{}
		if a.takeSTUN != "" {
			network.routed = routedSource()
		}
		se.SetNet(network)
	}

	var cfg webrtc.Configuration
	if a.takeSTUN != "" {
		cfg.ICEServers = []webrtc.ICEServer{{URLs: []string{a.takeSTUN}}}
	}

	api := webrtc.NewAPI(webrtc.WithMediaEngine(me), webrtc.WithSettingEngine(se))
	pc, err := api.NewPeerConnection(cfg)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]any{"error": "peer_init_failed"})
		return
	}

	sessionCtx, cancel := context.WithCancel(context.Background())

	var videoTrack *webrtc.TrackLocalStaticSample
	if req.Video {
		videoTrack, err = webrtc.NewTrackLocalStaticSample(
			webrtc.RTPCodecCapability{MimeType: webrtc.MimeTypeH264, ClockRate: 90000},
			"droiddive-screen",
			"droiddive-vision",
		)
		if err == nil {
			if _, addErr := pc.AddTrack(videoTrack); addErr != nil {
				videoTrack = nil
			}
		}
	}

	pc.OnConnectionStateChange(func(state webrtc.PeerConnectionState) {
		switch state {
		case webrtc.PeerConnectionStateConnected:
			if videoTrack != nil {
				go pumpH264Track(sessionCtx, videoTrack)
			}
		case webrtc.PeerConnectionStateFailed, webrtc.PeerConnectionStateDisconnected, webrtc.PeerConnectionStateClosed:
			cancel()
			_ = pc.Close()
		}
	})

	pc.OnDataChannel(func(dc *webrtc.DataChannel) {
		if dc.Label() != "dive" {
			return
		}
		dc.OnOpen(func() {
			if req.Events {
				go a.pumpDiveEventsToDC(sessionCtx, caller, dc)
			}
		})
		dc.OnMessage(func(msg webrtc.DataChannelMessage) {
			if !msg.IsString || len(msg.Data) > 64<<10 {
				return
			}
			var cmd struct {
				ID   any            `json:"id"`
				Type string         `json:"type"`
				Args map[string]any `json:"args"`
			}
			if json.Unmarshal(msg.Data, &cmd) != nil {
				return
			}
			action := "dive_act"
			if cmd.Type == "delta" {
				action = "dive_delta"
			} else if cmd.Type == "vision_frame" {
				action = "vision_frame"
			}
			if cmd.Args == nil {
				cmd.Args = map[string]any{}
			}
			go func() {
				res, callErr := a.callPhoneRPCWithMeta(sessionCtx, action, cmd.Args, caller, screenLeaseControlTTL.Milliseconds())
				resp := map[string]any{"id": cmd.ID, "type": "ack"}
				if callErr != nil {
					resp["error"] = callErr.Error()
				} else {
					resp["result"] = json.RawMessage(res)
				}
				if b, mErr := json.Marshal(resp); mErr == nil {
					_ = dc.SendText(string(b))
				}
			}()
		})
		dc.OnClose(func() {
			cancel()
		})
	})

	if err := pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeOffer, SDP: req.SDP}); err != nil {
		cancel()
		_ = pc.Close()
		writeJSON(w, http.StatusBadRequest, map[string]any{"error_code": "invalid_sdp", "error": err.Error()})
		return
	}
	answer, err := pc.CreateAnswer(nil)
	if err != nil {
		cancel()
		_ = pc.Close()
		writeJSON(w, http.StatusInternalServerError, map[string]any{"error": "sdp_answer_failed"})
		return
	}
	gatherDone := webrtc.GatheringCompletePromise(pc)
	if err := pc.SetLocalDescription(answer); err != nil {
		cancel()
		_ = pc.Close()
		writeJSON(w, http.StatusInternalServerError, map[string]any{"error": "local_sdp_failed"})
		return
	}

	select {
	case <-gatherDone:
	case <-time.After(3 * time.Second):
	case <-r.Context().Done():
		cancel()
		_ = pc.Close()
		return
	}

	local := pc.LocalDescription()
	if local == nil {
		cancel()
		_ = pc.Close()
		writeJSON(w, http.StatusInternalServerError, map[string]any{"error": "no_local_sdp"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":         true,
		"sdp":        local.SDP,
		"h264_track": videoTrack != nil,
	})
}

// pumpH264Track reads length-prefixed Annex-B H.264 NALUs from Android's hardware MediaCodec
// loopback stream (127.0.0.1:18789) and writes them directly into Pion's H.264 RTP VideoTrack.
func pumpH264Track(ctx context.Context, track *webrtc.TrackLocalStaticSample) {
	dialer := &net.Dialer{Timeout: 2 * time.Second}
	conn, err := dialer.DialContext(ctx, "tcp", h264LoopbackAddr)
	if err != nil {
		log.Printf("[DiveRTC] H.264 loopback unavailable (Phase 3 Live Vision not enabled): %v", err)
		return
	}
	defer conn.Close()
	go func() {
		<-ctx.Done()
		_ = conn.Close()
	}()

	br := bufio.NewReaderSize(conn, 128<<10)
	var hdr [12]byte
	if _, err := io.ReadFull(br, hdr[:]); err != nil {
		return
	}
	fps := binary.BigEndian.Uint32(hdr[8:12])
	if fps == 0 || fps > 60 {
		fps = 20
	}
	defaultDur := time.Second / time.Duration(fps)

	var frameHdr [13]byte
	var lastPTS int64 = -1
	for ctx.Err() == nil {
		if _, err := io.ReadFull(br, frameHdr[:]); err != nil {
			return
		}
		size := binary.BigEndian.Uint32(frameHdr[0:4])
		ptsUs := int64(binary.BigEndian.Uint64(frameHdr[4:12]))
		if size == 0 || size > 4<<20 {
			return
		}
		data := make([]byte, size)
		if _, err := io.ReadFull(br, data); err != nil {
			return
		}
		dur := defaultDur
		if lastPTS >= 0 && ptsUs > lastPTS {
			d := time.Duration(ptsUs-lastPTS) * time.Microsecond
			if d > 0 && d < 2*time.Second {
				dur = d
			}
		}
		lastPTS = ptsUs
		if err := track.WriteSample(media.Sample{Data: data, Duration: dur}); err != nil {
			return
		}
	}
}

func (a *App) pumpDiveEventsToDC(ctx context.Context, caller rpcCaller, dc *webrtc.DataChannel) {
	var sinceRev int64
	for ctx.Err() == nil {
		if a.isPaused() || a.callerRevoked(caller) {
			return
		}
		raw, err := a.callPhoneRPCWithMeta(ctx, "dive_delta", map[string]any{
			"since_rev":    sinceRev,
			"timeout_ms":   4000,
			"max_nodes":    80,
			"include_tree": true,
		}, caller, 0)
		if err != nil {
			time.Sleep(250 * time.Millisecond)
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
		if parsed.Changed {
			msg, _ := json.Marshal(map[string]any{"type": "delta", "data": json.RawMessage(raw)})
			if err := dc.SendText(string(msg)); err != nil {
				return
			}
		}
	}
}
