package me.hyunseob.droidpod;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * DroidDive Phase 3 Changed-Region (Dirty-Tile) Delta Encoder.
 *
 * Divides each scaled frame into 64x64 pixel tiles and computes fast 64-bit FNV-1a
 * hashes per tile (avoiding SHA-256 allocation overhead). Compares against the caller's
 * previous frame:
 *  - 0 changed tiles -> unchanged:true (0 image bytes transmitted)
 *  - <= 65% changed area -> crops and JPEG-encodes ONLY the minimal dirty bounding region
 *    and reports exact dirty tile cluster rects[] + coordinate mapping metadata
 *  - > 65% changed or mode=="full" or missing base -> full keyframe JPEG
 */
final class DirtyRegionEncoder {
    private static final int TILE = 64;
    private static final double FULL_FRAME_THRESHOLD = 0.65;
    private static final int MAX_CALLERS = 16;

    private static final class FrameState {
        final String frameId;
        final int width;
        final int height;
        final int cols;
        final int rows;
        final long[] hashes;

        FrameState(String frameId, int width, int height, int cols, int rows, long[] hashes) {
            this.frameId = frameId;
            this.width = width;
            this.height = height;
            this.cols = cols;
            this.rows = rows;
            this.hashes = hashes;
        }
    }

    private static final Map<String, FrameState> CALLER_FRAMES = new HashMap<>();

    private DirtyRegionEncoder() {}

    static void clearAll() {
        synchronized (CALLER_FRAMES) {
            CALLER_FRAMES.clear();
        }
    }

    static void clearCaller(String callerId) {
        synchronized (CALLER_FRAMES) {
            CALLER_FRAMES.remove(callerId == null ? "" : callerId);
        }
    }

    /**
     * Encodes source bitmap as either unchanged (0 bytes), dirty-region delta patch, or full keyframe.
     */
    static JSONObject encodeDelta(
            Bitmap source,
            Screenshot shot,
            String callerId,
            String baseFrameId,
            String mode,
            int quality,
            String captureSource,
            long sceneRev) throws Exception {
        String key = callerId == null ? "" : callerId;
        int targetW = shot.width;
        int targetH = shot.height;

        Bitmap scaled = source;
        if (source.getWidth() != targetW || source.getHeight() != targetH) {
            scaled = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888);
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
            new Canvas(scaled).drawBitmap(
                    source,
                    new Rect(0, 0, source.getWidth(), source.getHeight()),
                    new Rect(0, 0, targetW, targetH),
                    paint);
        }

        try {
            int cols = (targetW + TILE - 1) / TILE;
            int rows = (targetH + TILE - 1) / TILE;
            int totalTiles = cols * rows;
            long[] hashes = new long[totalTiles];
            int[] tilePixels = new int[TILE * TILE];

            FrameState prev;
            synchronized (CALLER_FRAMES) {
                prev = CALLER_FRAMES.get(key);
            }

            boolean forceFull = "full".equals(mode)
                    || prev == null
                    || prev.width != targetW
                    || prev.height != targetH
                    || prev.hashes.length != totalTiles
                    || (baseFrameId != null && !baseFrameId.isEmpty() && !baseFrameId.equals(prev.frameId));

            boolean[] dirtyMask = new boolean[totalTiles];
            int dirtyCount = 0;
            Rect union = new Rect();

            int idx = 0;
            for (int r = 0; r < rows; r++) {
                int y = r * TILE;
                int h = Math.min(TILE, targetH - y);
                for (int c = 0; c < cols; c++) {
                    int x = c * TILE;
                    int w = Math.min(TILE, targetW - x);
                    scaled.getPixels(tilePixels, 0, w, x, y, w, h);
                    long hash = fnv1a64(tilePixels, w * h);
                    hashes[idx] = hash;
                    boolean changed = forceFull || prev.hashes[idx] != hash;
                    if (changed) {
                        dirtyMask[idx] = true;
                        dirtyCount++;
                        union.union(x, y, x + w, y + h);
                    }
                    idx++;
                }
            }

            double changedRatio = totalTiles > 0 ? (double) dirtyCount / totalTiles : 1.0;

            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("frame_id", shot.id);
            out.put("screenshot_id", shot.id);
            out.put("screen_width", shot.screenWidth);
            out.put("screen_height", shot.screenHeight);
            out.put("image_width", targetW);
            out.put("image_height", targetH);
            out.put("rotation", shot.rotation);
            if (shot.fgPkg != null) out.put("package", shot.fgPkg);
            out.put("scene_rev", sceneRev);
            out.put("capture_source", captureSource);
            out.put("dirty_tiles", dirtyCount);
            out.put("total_tiles", totalTiles);
            out.put("changed_ratio", Math.round(changedRatio * 1000.0) / 1000.0);

            if (!forceFull && dirtyCount == 0) {
                // Keep previous frameId valid while reporting zero-byte unchanged frame.
                out.put("unchanged", true);
                out.put("is_keyframe", false);
                out.put("base_frame_id", prev.frameId);
                out.put("frame_id", prev.frameId);
                return out;
            }

            // Store new tile state for this caller.
            synchronized (CALLER_FRAMES) {
                if (CALLER_FRAMES.size() >= MAX_CALLERS && !CALLER_FRAMES.containsKey(key)) {
                    CALLER_FRAMES.clear();
                }
                CALLER_FRAMES.put(key, new FrameState(shot.id, targetW, targetH, cols, rows, hashes));
            }

            double unionRatio = (double) union.width() * union.height() / Math.max(1.0, (double) targetW * targetH);
            boolean sendPatch = !forceFull && unionRatio <= FULL_FRAME_THRESHOLD
                    && (union.width() < targetW || union.height() < targetH);

            int clampedQuality = Math.max(30, Math.min(quality, 95));
            out.put("unchanged", false);

            if (sendPatch) {
                out.put("is_keyframe", false);
                out.put("delta_mode", "dirty_region");
                out.put("base_frame_id", prev.frameId);
                out.put("patch_x", union.left);
                out.put("patch_y", union.top);
                out.put("patch_width", union.width());
                out.put("patch_height", union.height());
                out.put("dirty_rects", clusterDirtyRects(dirtyMask, cols, rows, targetW, targetH));

                Bitmap patch = Bitmap.createBitmap(scaled, union.left, union.top, union.width(), union.height());
                try {
                    byte[] jpeg = compressJpeg(patch, clampedQuality);
                    out.put("mime_type", "image/jpeg");
                    out.put("bytes", jpeg.length);
                    out.put("base64", Base64.encodeToString(jpeg, Base64.NO_WRAP));
                } finally {
                    patch.recycle();
                }
            } else {
                out.put("is_keyframe", true);
                out.put("delta_mode", "full_frame");
                if (shot.step > 0) {
                    Bitmap mutable = scaled.isMutable() ? scaled : scaled.copy(Bitmap.Config.ARGB_8888, true);
                    try {
                        Screenshot.Encoded enc = shot.encode(mutable, clampedQuality);
                        out.put("mime_type", "image/jpeg");
                        out.put("bytes", enc.jpeg.length);
                        out.put("base64", Base64.encodeToString(enc.jpeg, Base64.NO_WRAP));
                        out.put("grid", true);
                        out.put("grid_step", shot.step);
                    } finally {
                        if (mutable != scaled) mutable.recycle();
                    }
                } else {
                    byte[] jpeg = compressJpeg(scaled, clampedQuality);
                    out.put("mime_type", "image/jpeg");
                    out.put("bytes", jpeg.length);
                    out.put("base64", Base64.encodeToString(jpeg, Base64.NO_WRAP));
                }
            }
            return out;
        } finally {
            if (scaled != source) scaled.recycle();
        }
    }

    /** Ultra-fast 64-bit FNV-1a hash over ARGB pixel array. */
    static long fnv1a64(int[] pixels, int count) {
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < count; i++) {
            int p = pixels[i];
            h ^= (p & 0xff);
            h *= 0x100000001b3L;
            h ^= ((p >>> 8) & 0xff);
            h *= 0x100000001b3L;
            h ^= ((p >>> 16) & 0xff);
            h *= 0x100000001b3L;
        }
        return h;
    }

    private static byte[] compressJpeg(Bitmap bmp, int quality) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        if (!bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos)) {
            throw new IllegalStateException("JPEG compression failed");
        }
        return bos.toByteArray();
    }

    /** Groups connected dirty tiles into tight bounding boxes (max 8) for spatial awareness. */
    private static JSONArray clusterDirtyRects(boolean[] mask, int cols, int rows, int maxW, int maxH) {
        boolean[] visited = new boolean[mask.length];
        List<Rect> rects = new ArrayList<>();
        int[] queue = new int[mask.length];
        for (int i = 0; i < mask.length; i++) {
            if (!mask[i] || visited[i]) continue;
            int head = 0, tail = 0;
            queue[tail++] = i;
            visited[i] = true;
            Rect box = new Rect();
            while (head < tail) {
                int cur = queue[head++];
                int r = cur / cols;
                int c = cur % cols;
                int x = c * TILE;
                int y = r * TILE;
                box.union(x, y, Math.min(maxW, x + TILE), Math.min(maxH, y + TILE));
                int[] dr = {-1, 1, 0, 0};
                int[] dc = {0, 0, -1, 1};
                for (int d = 0; d < 4; d++) {
                    int nr = r + dr[d];
                    int nc = c + dc[d];
                    if (nr >= 0 && nr < rows && nc >= 0 && nc < cols) {
                        int ni = nr * cols + nc;
                        if (mask[ni] && !visited[ni]) {
                            visited[ni] = true;
                            queue[tail++] = ni;
                        }
                    }
                }
            }
            rects.add(box);
            if (rects.size() >= 8) break;
        }
        JSONArray arr = new JSONArray();
        for (Rect r : rects) {
            try {
                arr.put(new JSONObject()
                        .put("x", r.left)
                        .put("y", r.top)
                        .put("width", r.width())
                        .put("height", r.height()));
            } catch (Exception ignored) {}
        }
        return arr;
    }
}
