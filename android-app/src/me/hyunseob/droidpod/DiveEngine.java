package me.hyunseob.droidpod;

import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * DroidDive Phase 2 Core Engine:
 * 1. Atomic Micro-Action Fast Path (dive_act): executes declarative ops[] directly in Java,
 *    bypassing libtsgo typechecking and Goja VM startup, with optional scene_rev optimistic guard
 *    and turbo 32ms taps.
 * 2. Event-Driven Accessibility UI Delta (dive_delta): wakes immediately on AccessibilityEvents
 *    and computes incremental tree line diffs (added/removed lines) per caller, plus automatic
 *    Phase 2 vs Phase 3 routing recommendations.
 */
final class DiveEngine {
    private static final int EVENT_RING_SIZE = 64;
    private static final int MAX_CALLER_SNAPSHOTS = 16;
    private static final int MAX_BATCH_OPS = 24;

    private static final class UiEventRecord {
        final long rev;
        final long tsMs;
        final String type;
        final String pkg;

        UiEventRecord(long rev, long tsMs, String type, String pkg) {
            this.rev = rev;
            this.tsMs = tsMs;
            this.type = type;
            this.pkg = pkg;
        }
    }

    private static final class CallerTreeState {
        String pkg = "";
        long rev = 0L;
        List<String> lines = new ArrayList<>();
    }

    private static final ArrayDeque<UiEventRecord> EVENT_RING = new ArrayDeque<>(EVENT_RING_SIZE);
    private static final Map<String, CallerTreeState> CALLER_TREES = new HashMap<>();

    private DiveEngine() {}

    static void recordEvent(int eventType, String pkg, long rev) {
        String name = eventTypeName(eventType);
        if (name == null) return;
        long now = System.currentTimeMillis();
        synchronized (EVENT_RING) {
            if (EVENT_RING.size() >= EVENT_RING_SIZE) {
                EVENT_RING.removeFirst();
            }
            EVENT_RING.addLast(new UiEventRecord(rev, now, name, pkg == null ? "" : pkg));
        }
    }

    static void clearSnapshots() {
        synchronized (CALLER_TREES) {
            CALLER_TREES.clear();
        }
    }

    private static String eventTypeName(int type) {
        switch (type) {
            case AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED: return "window_state";
            case AccessibilityEvent.TYPE_WINDOWS_CHANGED: return "windows_changed";
            case AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED: return "content_changed";
            case AccessibilityEvent.TYPE_VIEW_SCROLLED: return "scrolled";
            case AccessibilityEvent.TYPE_VIEW_CLICKED: return "clicked";
            case AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED: return "text_changed";
            case AccessibilityEvent.TYPE_VIEW_FOCUSED: return "focused";
            case AccessibilityEvent.TYPE_VIEW_SELECTED: return "selected";
            default: return null;
        }
    }

    static JSONArray eventsSince(long sinceRev) {
        JSONArray arr = new JSONArray();
        synchronized (EVENT_RING) {
            for (UiEventRecord rec : EVENT_RING) {
                if (rec.rev > sinceRev) {
                    try {
                        JSONObject o = new JSONObject();
                        o.put("rev", rec.rev);
                        o.put("ts", rec.tsMs);
                        o.put("type", rec.type);
                        if (!rec.pkg.isEmpty()) o.put("package", rec.pkg);
                        arr.put(o);
                    } catch (JSONException ignored) {}
                }
            }
        }
        return arr;
    }

    /**
     * Phase 2 Event-Driven UI Delta: waits until uiRevision > since_rev (or timeout_ms),
     * reads compact tree, computes line-level diff vs caller's previous snapshot, and
     * computes Phase 2 vs Phase 3 routing guidance.
     */
    static JSONObject awaitDelta(PhoneAccessibilityService ax, JSONObject p, long deadline) throws Exception {
        long sinceRev = p.optLong("since_rev", 0L);
        int timeoutMs = Math.max(0, Math.min(p.optInt("timeout_ms", 2500), 10000));
        int maxNodes = Math.max(10, Math.min(p.optInt("max_nodes", 80), 300));
        boolean includeTree = p.optBoolean("include_tree", true);
        String callerId = p.optString(RpcDispatcher.PARAM_CALLER_ID, "");

        ax.guardScreen(false, deadline);

        long currentRev = ax.currentUiRevision();
        boolean changed = sinceRev <= 0L || currentRev > sinceRev;
        if (!changed && timeoutMs > 0) {
            long budgetLeft = Math.max(0L, deadline - SystemClock.uptimeMillis() - 400L);
            long waitMs = Math.min(timeoutMs, budgetLeft);
            if (waitMs > 0) {
                changed = ax.awaitUiChange(sinceRev, waitMs);
                currentRev = ax.currentUiRevision();
            }
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("changed", changed);
        out.put("scene_rev", currentRev);
        out.put("events", eventsSince(sinceRev));

        if (!includeTree) {
            out.put("package", PhoneAccessibilityService.lastPackage);
            appendPhaseRecommendation(out, -1, PhoneAccessibilityService.lastPackage, "");
            return out;
        }

        JSONObject treeParams = new JSONObject();
        treeParams.put("format", "compact");
        treeParams.put("only_interactive", true);
        treeParams.put("max_nodes", maxNodes);
        treeParams.put("settle", "none");
        if (!callerId.isEmpty()) treeParams.put(RpcDispatcher.PARAM_CALLER_ID, callerId);

        JSONObject treeResp = ax.getTree(treeParams, deadline);
        JSONObject screen = treeResp.optJSONObject("screen");
        if (screen == null) screen = treeResp;

        String pkg = screen.optString("package", PhoneAccessibilityService.lastPackage);
        int nodeCount = screen.optInt("node_count", 0);
        String compactTree = screen.optString("tree", "");

        out.put("package", pkg);
        out.put("node_count", nodeCount);
        out.put("ime_visible", screen.optBoolean("ime_visible", false));
        out.put("truncated", screen.optBoolean("truncated", false));

        List<String> newLines = splitLines(compactTree);
        boolean sentDiff = false;
        synchronized (CALLER_TREES) {
            CallerTreeState prev = CALLER_TREES.get(callerId);
            if (prev != null && sinceRev > 0L && pkg.equals(prev.pkg) && !prev.lines.isEmpty()) {
                Set<String> prevSet = new LinkedHashSet<>(prev.lines);
                Set<String> newSet = new LinkedHashSet<>(newLines);
                JSONArray added = new JSONArray();
                JSONArray removed = new JSONArray();
                for (String l : newLines) {
                    if (!prevSet.contains(l)) added.put(l);
                }
                for (String l : prev.lines) {
                    if (!newSet.contains(l)) removed.put(l);
                }
                // Only send incremental diff when smaller than sending full tree
                if (added.length() + removed.length() < Math.max(12, newLines.size() * 2 / 3)) {
                    out.put("diff_mode", "incremental");
                    out.put("added_lines", added);
                    out.put("removed_lines", removed);
                    sentDiff = true;
                }
            }
            if (CALLER_TREES.size() >= MAX_CALLER_SNAPSHOTS && !CALLER_TREES.containsKey(callerId)) {
                CALLER_TREES.clear();
            }
            CallerTreeState next = new CallerTreeState();
            next.pkg = pkg;
            next.rev = currentRev;
            next.lines = newLines;
            CALLER_TREES.put(callerId, next);
        }

        if (!sentDiff) {
            out.put("diff_mode", "full");
            out.put("tree", compactTree);
        }

        appendPhaseRecommendation(out, nodeCount, pkg, compactTree);
        return out;
    }

    /**
     * Phase 2 Atomic Micro-Action Fast Path:
     * Executes ops[] sequentially inside Java with optional scene_rev guard and turbo 32ms taps.
     */
    static JSONObject executeActBatch(
            RpcDispatcher dispatcher, PhoneAccessibilityService ax, JSONObject p, long deadline) throws Exception {
        long startMs = SystemClock.uptimeMillis();
        String callerId = p.optString(RpcDispatcher.PARAM_CALLER_ID, "");
        String mode = p.optString("mode", "turbo");
        if (!"turbo".equals(mode) && !"fast".equals(mode) && !"normal".equals(mode)) {
            throw BridgeException.notSent("invalid_args", "mode must be turbo, fast, or normal.");
        }
        boolean turbo = "turbo".equals(mode);
        boolean returnFinalTree = p.optBoolean("return_final_tree", true);
        long expectedRev = p.optLong("scene_rev", 0L);

        JSONArray ops = p.optJSONArray("ops");
        if (ops == null || ops.length() == 0) {
            throw BridgeException.notSent("invalid_args", "ops must be a non-empty array.");
        }
        if (ops.length() > MAX_BATCH_OPS) {
            throw BridgeException.notSent("invalid_args", "ops supports at most " + MAX_BATCH_OPS + " items.");
        }

        if (BrowserDisplay.privateScreen()) {
            throw BridgeException.guarded("protected_ui", "The on-device browser is private.");
        }
        ax.guardScreen(false, deadline);

        // Optimistic scene_rev guard: abort before sending any input if screen already changed.
        long actualRev = ax.currentUiRevision();
        if (expectedRev > 0L && actualRev != expectedRev) {
            JSONObject stale = new JSONObject();
            stale.put("ok", false);
            stale.put("outcome", BridgeException.NOT_SENT);
            stale.put("error_code", "stale_scene");
            stale.put("error", "Screen changed since scene_rev " + expectedRev + " (current: " + actualRev + ").");
            stale.put("expected_rev", expectedRev);
            stale.put("scene_rev", actualRev);
            stale.put("executed_ops", 0);
            stale.put("mutating_ops", 0);
            if (returnFinalTree) {
                JSONObject tp = new JSONObject().put("format", "compact").put("settle", "none").put("max_nodes", 80);
                if (!callerId.isEmpty()) tp.put(RpcDispatcher.PARAM_CALLER_ID, callerId);
                try {
                    JSONObject treeResp = ax.getTree(tp, deadline);
                    JSONObject sc = treeResp.optJSONObject("screen");
                    stale.put("screen", sc != null ? sc : treeResp);
                } catch (Exception ignored) {}
            }
            return stale;
        }

        int executed = 0;
        int mutating = 0;
        String outcome = BridgeException.NOT_SENT;
        JSONArray results = new JSONArray();
        String stepSettle = turbo ? "none" : ("fast".equals(mode) ? "fast" : "normal");

        for (int i = 0; i < ops.length(); i++) {
            JSONObject opObj = ops.optJSONObject(i);
            if (opObj == null) {
                throw BridgeException.notSent("invalid_args", "ops[" + i + "] must be an object.");
            }
            String op = opObj.optString("op", "").trim();
            if (op.isEmpty()) {
                throw BridgeException.notSent("invalid_args", "ops[" + i + "] missing op.");
            }

            JSONObject stepParams = copyWithoutOp(opObj, callerId);
            boolean isLast = (i == ops.length() - 1);
            JSONObject stepResult;
            boolean stepMutates = true;

            try {
                switch (op) {
                    case "tap":
                    case "click": {
                        if (!stepParams.has("settle")) stepParams.put("settle", stepSettle);
                        if (!stepParams.has("return_tree")) stepParams.put("return_tree", false);
                        if (turbo) stepParams.put("_turbo", true);
                        stepResult = ax.click(stepParams);
                        break;
                    }
                    case "type": {
                        if (!stepParams.has("settle")) stepParams.put("settle", stepSettle);
                        if (!stepParams.has("return_tree")) stepParams.put("return_tree", false);
                        stepResult = ax.typeText(stepParams, deadline);
                        break;
                    }
                    case "scroll": {
                        if (!stepParams.has("settle")) stepParams.put("settle", turbo ? "fast" : stepSettle);
                        if (!stepParams.has("return_tree")) stepParams.put("return_tree", false);
                        stepResult = ax.scroll(stepParams, deadline);
                        break;
                    }
                    case "key": {
                        if (!stepParams.has("settle")) stepParams.put("settle", stepSettle);
                        if (!stepParams.has("return_tree")) stepParams.put("return_tree", false);
                        stepResult = ax.pressKey(stepParams, deadline);
                        break;
                    }
                    case "wait": {
                        stepMutates = false;
                        boolean hasCondition = stepParams.has("text") || stepParams.has("text_gone")
                                || stepParams.has("package") || stepParams.has("desc")
                                || stepParams.has("hint") || stepParams.has("text_regex")
                                || stepParams.has("res_id") || stepParams.has("class")
                                || stepParams.has("editable") || stepParams.has("clickable");
                        if (!hasCondition && (stepParams.has("ms") || stepParams.has("duration_ms"))) {
                            int ms = stepParams.has("ms") ? stepParams.optInt("ms", 0) : stepParams.optInt("duration_ms", 0);
                            if (ms < 0 || ms > 10000) {
                                throw BridgeException.notSent("invalid_args", "wait.ms must be between 0 and 10000.");
                            }
                            long budget = Math.max(0L, deadline - SystemClock.uptimeMillis() - 250L);
                            long sleepMs = Math.min(ms, budget);
                            if (sleepMs > 0) SystemClock.sleep(sleepMs);
                            stepResult = new JSONObject().put("matched", true).put("waited_ms", sleepMs);
                        } else {
                            if (stepParams.has("ms") && !stepParams.has("timeout_ms")) {
                                stepParams.put("timeout_ms", stepParams.remove("ms"));
                            } else {
                                stepParams.remove("ms");
                            }
                            if (!stepParams.has("settle")) stepParams.put("settle", "none");
                            if (!stepParams.has("return_tree")) stepParams.put("return_tree", false);
                            stepResult = ax.waitFor(stepParams, deadline);
                            if (!stepResult.optBoolean("matched", false)) {
                                throw BridgeException.failed("wait_timeout", "Condition not matched in ops[" + i + "].");
                            }
                        }
                        break;
                    }
                    case "open_app": {
                        if (!stepParams.has("app") && stepParams.has("package")) {
                            stepParams.put("app", stepParams.remove("package"));
                        }
                        if (!stepParams.has("settle")) stepParams.put("settle", stepSettle);
                        if (!stepParams.has("return_tree")) stepParams.put("return_tree", false);
                        stepResult = dispatcher.openAppFromDive(stepParams, deadline);
                        break;
                    }
                    case "open_url": {
                        if (!stepParams.has("settle")) stepParams.put("settle", stepSettle);
                        if (!stepParams.has("return_tree")) stepParams.put("return_tree", false);
                        stepResult = dispatcher.openUrlFromDive(stepParams, deadline);
                        break;
                    }
                    case "global_action": {
                        if (!stepParams.has("settle")) stepParams.put("settle", stepSettle);
                        if (!stepParams.has("return_tree")) stepParams.put("return_tree", false);
                        stepResult = ax.performGlobal(stepParams);
                        break;
                    }
                    case "read": {
                        stepMutates = false;
                        if (!stepParams.has("format")) stepParams.put("format", "compact");
                        if (!stepParams.has("settle")) stepParams.put("settle", isLast ? "fast" : "none");
                        stepResult = ax.getTree(stepParams, deadline);
                        break;
                    }
                    default:
                        throw BridgeException.notSent("invalid_args", "Unsupported act op: " + op);
                }
            } catch (BridgeException e) {
                if (BridgeException.SENT.equals(e.outcome)) {
                    outcome = BridgeException.SENT;
                } else if (BridgeException.UNKNOWN.equals(e.outcome)) {
                    outcome = BridgeException.UNKNOWN;
                }
                JSONObject errOut = new JSONObject();
                errOut.put("ok", false);
                errOut.put("outcome", outcome);
                errOut.put("failed_index", i);
                errOut.put("failed_op", op);
                errOut.put("error_code", e.code);
                errOut.put("error", e.getMessage());
                errOut.put("executed_ops", executed);
                errOut.put("mutating_ops", mutating);
                errOut.put("scene_rev", ax.currentUiRevision());
                errOut.put("took_ms", SystemClock.uptimeMillis() - startMs);
                errOut.put("results", results);
                if (returnFinalTree) {
                    try {
                        JSONObject tp = new JSONObject().put("format", "compact").put("settle", "none").put("max_nodes", 80);
                        if (!callerId.isEmpty()) tp.put(RpcDispatcher.PARAM_CALLER_ID, callerId);
                        JSONObject tr = ax.getTree(tp, deadline);
                        JSONObject sc = tr.optJSONObject("screen");
                        errOut.put("screen", sc != null ? sc : tr);
                    } catch (Exception ignored) {}
                }
                return errOut;
            }

            executed++;
            String stepOutcome = stepResult.optString("outcome", "");
            if (stepMutates && BridgeException.SENT.equals(stepOutcome)) {
                mutating++;
                if (!BridgeException.UNKNOWN.equals(outcome)) outcome = BridgeException.SENT;
            } else if (BridgeException.UNKNOWN.equals(stepOutcome)) {
                outcome = BridgeException.UNKNOWN;
            }

            JSONObject summary = new JSONObject();
            summary.put("index", i);
            summary.put("op", op);
            if (!stepOutcome.isEmpty()) summary.put("outcome", stepOutcome);
            if (stepResult.has("method")) summary.put("method", stepResult.optString("method"));
            if (stepResult.has("matched")) summary.put("matched", stepResult.optBoolean("matched"));
            if (stepResult.has("launched")) summary.put("launched", stepResult.optBoolean("launched"));
            if (stepResult.has("value_matches")) summary.put("value_matches", stepResult.opt("value_matches"));
            results.put(summary);
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("mode", mode);
        out.put("outcome", outcome);
        out.put("executed_ops", executed);
        out.put("mutating_ops", mutating);
        out.put("scene_rev", ax.currentUiRevision());
        out.put("took_ms", SystemClock.uptimeMillis() - startMs);
        out.put("results", results);

        if (returnFinalTree) {
            JSONObject tp = new JSONObject();
            tp.put("format", "compact");
            tp.put("only_interactive", true);
            tp.put("max_nodes", 80);
            tp.put("settle", turbo ? "fast" : "normal");
            if (!callerId.isEmpty()) tp.put(RpcDispatcher.PARAM_CALLER_ID, callerId);
            try {
                JSONObject tr = ax.getTree(tp, deadline);
                JSONObject sc = tr.optJSONObject("screen");
                JSONObject finalScreen = sc != null ? sc : tr;
                out.put("screen", finalScreen);
                appendPhaseRecommendation(
                        out,
                        finalScreen.optInt("node_count", 0),
                        finalScreen.optString("package", PhoneAccessibilityService.lastPackage),
                        finalScreen.optString("tree", ""));
            } catch (Exception ignored) {}
        }
        return out;
    }

    static JSONObject statusJson(PhoneAccessibilityService ax) throws JSONException {
        JSONObject dive = new JSONObject();
        dive.put("app", "DroidDive");
        dive.put("phase2_ready", ax != null);
        dive.put("phase2_turbo_tap_ms", 32);
        dive.put("phase3_live_vision_active", LiveVisionCapture.isActive());
        dive.put("phase3_dirty_region_delta", true);
        dive.put("phase3_webrtc_h264", LiveVisionCapture.isActive());
        dive.put("scene_rev", ax != null ? ax.currentUiRevision() : 0L);
        String pkg = PhoneAccessibilityService.lastPackage;
        appendPhaseRecommendation(dive, -1, pkg, "");
        return dive;
    }

    /**
     * Recommends Phase 2 (semantic turbo) vs Phase 3 (live dirty-region vision) based on
     * tree density, canvas/game heuristics, and whether Live Vision is currently active.
     */
    static void appendPhaseRecommendation(JSONObject out, int nodeCount, String pkg, String compactTree)
            throws JSONException {
        String lowerPkg = pkg == null ? "" : pkg.toLowerCase(java.util.Locale.ROOT);
        boolean canvasHeavy = compactTree != null && (compactTree.contains("SurfaceView")
                || compactTree.contains("GLSurfaceView") || compactTree.contains("TextureView")
                || compactTree.contains("UnityPlayer"));
        boolean sparseTree = nodeCount >= 0 && nodeCount <= 5 && !lowerPkg.isEmpty()
                && !lowerPkg.contains("launcher") && !lowerPkg.contains("systemui");
        boolean mapOrGame = lowerPkg.contains("maps") || lowerPkg.contains("nmap")
                || lowerPkg.contains("kakaomap") || lowerPkg.contains("game")
                || lowerPkg.contains("unity") || lowerPkg.contains("roblox");

        if (canvasHeavy || sparseTree || mapOrGame) {
            out.put("recommended_phase", "phase3");
            out.put("recommend_reason", canvasHeavy ? "canvas_surface_detected"
                    : sparseTree ? "sparse_accessibility_tree" : "spatial_map_or_game_app");
        } else {
            out.put("recommended_phase", "phase2");
            out.put("recommend_reason", "rich_semantic_accessibility_tree");
        }
    }

    private static JSONObject copyWithoutOp(JSONObject src, String callerId) throws JSONException {
        JSONObject dst = new JSONObject();
        JSONArray names = src.names();
        if (names != null) {
            for (int i = 0; i < names.length(); i++) {
                String k = names.getString(i);
                if (!"op".equals(k)) {
                    dst.put(k, src.get(k));
                }
            }
        }
        if (!callerId.isEmpty() && !dst.has(RpcDispatcher.PARAM_CALLER_ID)) {
            dst.put(RpcDispatcher.PARAM_CALLER_ID, callerId);
        }
        return dst;
    }

    private static List<String> splitLines(String text) {
        if (text == null || text.isEmpty()) return new ArrayList<>();
        return Arrays.asList(text.split("\n"));
    }
}
