package com.wanshuang.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 下载任务的单一事实来源。
 *
 * Http 只负责传输，这里保存每个文件及每个 Range 分片的真实进度、速度、状态和错误，
 * 前端通过 mc:downloadCenter 事件与快照读取，不自行推算或伪造进度。
 */
final class DownloadCenter {

    private static final Object LOCK = new Object();
    private static final int MAX_TASKS = 80;
    private static final long EMIT_INTERVAL_MS = 220L;
    private static final AtomicLong SEQ = new AtomicLong(0L);
    private static final LinkedHashMap<String, Task> TASKS = new LinkedHashMap<>();

    private DownloadCenter() {}

    static final class Segment {
        int index;
        long start;
        long end;
        long done;
        long speed;
        String status = "waiting";
        private long speedAt;
        private long speedBytes;

        JSONObject json() {
            JSONObject o = new JSONObject();
            try {
                long size = Math.max(0L, end - start + 1L);
                o.put("index", index);
                o.put("start", start);
                o.put("end", end);
                o.put("done", done);
                o.put("size", size);
                o.put("speed", speed);
                o.put("status", status);
                o.put("percent", size > 0 ? Math.min(100, (int) (done * 100L / size)) : 0);
            } catch (Exception ignored) {}
            return o;
        }
    }

    static final class Task {
        String id;
        String url;
        String path;
        String name;
        String status = "probing";
        String mode = "probe";
        String error = "";
        String notice = "";
        long total = -1L;
        long done;
        long speed;
        int threads;
        boolean rangeSupported;
        boolean cancelRequested;
        final long createdAt = System.currentTimeMillis();
        long updatedAt = createdAt;
        final List<Segment> segments = new ArrayList<>();
        final List<HttpURLConnection> connections = new ArrayList<>();
        private long lastEmit;
        private long speedAt;
        private long speedBytes;

        JSONObject json() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("url", url);
                o.put("path", path);
                o.put("name", name);
                o.put("status", status);
                o.put("mode", mode);
                o.put("error", error);
                o.put("notice", notice);
                o.put("total", total);
                o.put("done", done);
                o.put("speed", speed);
                o.put("threads", threads);
                o.put("rangeSupported", rangeSupported);
                o.put("createdAt", createdAt);
                o.put("updatedAt", updatedAt);
                o.put("percent", total > 0 ? Math.max(0, Math.min(100, (int) (done * 100L / total))) : 0);
                o.put("indeterminate", total <= 0);
                long eta = speed > 0 && total > done ? (total - done) / speed : -1L;
                o.put("eta", eta);
                JSONArray ss = new JSONArray();
                for (Segment s : segments) ss.put(s.json());
                o.put("segments", ss);
            } catch (Exception ignored) {}
            return o;
        }
    }

    static Task begin(String url, File dest, int threads) {
        Task t = new Task();
        t.id = "dl" + System.currentTimeMillis() + "_" + SEQ.incrementAndGet();
        t.url = url == null ? "" : url;
        t.path = dest == null ? "" : dest.getAbsolutePath();
        t.name = dest == null ? "未命名文件" : dest.getName();
        t.threads = Math.max(1, threads);
        synchronized (LOCK) {
            TASKS.put(t.id, t);
            trimLocked();
            emitLocked(t, true);
        }
        return t;
    }

    static void range(Task t, boolean supported, long total) {
        if (t == null) return;
        synchronized (LOCK) {
            t.rangeSupported = supported;
            if (total > 0) t.total = total;
            t.updatedAt = System.currentTimeMillis();
            emitLocked(t, true);
        }
    }

    /** 重置为单连接或 N 个等长分片；lastChunk 的 end 由 Http 修正为 total-1。 */
    static void mode(Task t, String mode, int count, long total, long chunk) {
        if (t == null) return;
        synchronized (LOCK) {
            if (!t.error.isEmpty() && "single".equals(mode)) {
                t.notice = "分片连接未成功，已自动回退单连接";
            }
            t.mode = mode;
            t.threads = "single".equals(mode) ? 1 : Math.max(1, count);
            t.status = "downloading";
            t.error = "";
            t.done = 0L;
            t.speed = 0L;
            t.speedAt = 0L;
            t.speedBytes = 0L;
            if (total > 0) t.total = total;
            t.segments.clear();
            int n = Math.max(1, count);
            for (int i = 0; i < n; i++) {
                Segment s = new Segment();
                s.index = i;
                if ("single".equals(mode)) {
                    s.start = 0L;
                    s.end = Math.max(-1L, total - 1L);
                    s.status = "downloading";
                } else {
                    s.start = i * chunk;
                    s.end = i == n - 1 ? total - 1L : s.start + chunk - 1L;
                    s.status = "waiting";
                }
                s.speedAt = System.currentTimeMillis();
                t.segments.add(s);
            }
            t.updatedAt = System.currentTimeMillis();
            emitLocked(t, true);
        }
    }

    static void segmentState(Task t, int index, String status) {
        if (t == null) return;
        synchronized (LOCK) {
            Segment s = segmentAt(t, index);
            if (s != null) s.status = status;
            t.updatedAt = System.currentTimeMillis();
            emitLocked(t, "done".equals(status) || "error".equals(status));
        }
    }

    static void progress(Task t, int index, long segmentDone, long totalDone, long total) {
        if (t == null || t.cancelRequested) return;
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            t.done = Math.max(0L, totalDone);
            if (total > 0) t.total = total;
            Segment s = segmentAt(t, index);
            if (s != null) {
                s.done = Math.max(0L, segmentDone);
                s.status = s.end >= s.start && s.done >= s.end - s.start + 1L ? "done" : "downloading";
                if (now - s.speedAt >= 500L) {
                    long delta = s.done - s.speedBytes;
                    long dt = now - s.speedAt;
                    s.speed = delta >= 0 && dt > 0 ? delta * 1000L / dt : 0L;
                    s.speedBytes = s.done;
                    s.speedAt = now;
                }
            }
            if (t.speedAt == 0L) {
                t.speedAt = now;
                t.speedBytes = t.done;
            } else if (now - t.speedAt >= 500L) {
                long delta = t.done - t.speedBytes;
                long dt = now - t.speedAt;
                t.speed = delta >= 0 && dt > 0 ? delta * 1000L / dt : 0L;
                t.speedBytes = t.done;
                t.speedAt = now;
            }
            t.updatedAt = now;
            emitLocked(t, false);
        }
    }

    static void noteError(Task t, String error) {
        if (t == null || t.cancelRequested) return;
        synchronized (LOCK) {
            t.error = error == null ? "下载失败" : error;
            t.updatedAt = System.currentTimeMillis();
        }
    }

    static void finish(Task t, boolean success, String error) {
        if (t == null) return;
        synchronized (LOCK) {
            if (t.cancelRequested) {
                t.status = "cancelled";
                t.error = "已取消下载";
            } else if (success) {
                t.status = "done";
                t.error = "";
                t.speed = 0L;
                if (t.total > 0) t.done = t.total;
                for (Segment s : t.segments) {
                    s.status = "done";
                    s.speed = 0L;
                    long size = Math.max(0L, s.end - s.start + 1L);
                    if (size > 0) s.done = size;
                }
            } else {
                t.status = "error";
                t.error = error == null || error.isEmpty()
                        ? (t.error.isEmpty() ? "下载失败，请重试" : t.error) : error;
                t.speed = 0L;
                for (Segment s : t.segments) {
                    if ("downloading".equals(s.status)) s.status = "error";
                    s.speed = 0L;
                }
            }
            closeConnectionsLocked(t);
            t.updatedAt = System.currentTimeMillis();
            emitLocked(t, true);
            trimLocked();
        }
    }

    static boolean isCancelled(Task t) {
        if (t == null) return false;
        synchronized (LOCK) { return t.cancelRequested; }
    }

    static void checkCancelled(Task t) throws java.io.IOException {
        if (isCancelled(t)) throw new java.io.IOException("已取消下载");
    }

    static void register(Task t, HttpURLConnection c) {
        if (t == null || c == null) return;
        synchronized (LOCK) {
            if (t.cancelRequested) {
                try { c.disconnect(); } catch (Throwable ignored) {}
                return;
            }
            t.connections.add(c);
        }
    }

    static void unregister(Task t, HttpURLConnection c) {
        if (t == null || c == null) return;
        synchronized (LOCK) { t.connections.remove(c); }
    }

    static boolean cancel(String id) {
        synchronized (LOCK) {
            Task t = TASKS.get(id);
            if (t == null || !isActiveStatus(t.status)) return false;
            t.cancelRequested = true;
            t.status = "cancelling";
            closeConnectionsLocked(t);
            t.updatedAt = System.currentTimeMillis();
            emitLocked(t, true);
            return true;
        }
    }

    static int cancelAll() {
        int count = 0;
        synchronized (LOCK) {
            for (Task t : TASKS.values()) {
                if (!isActiveStatus(t.status)) continue;
                t.cancelRequested = true;
                t.status = "cancelling";
                closeConnectionsLocked(t);
                t.updatedAt = System.currentTimeMillis();
                emitLocked(t, true);
                count++;
            }
        }
        return count;
    }

    static int clearFinished() {
        int count = 0;
        synchronized (LOCK) {
            Iterator<Map.Entry<String, Task>> it = TASKS.entrySet().iterator();
            while (it.hasNext()) {
                String status = it.next().getValue().status;
                if ("done".equals(status) || "error".equals(status) || "cancelled".equals(status)) {
                    it.remove();
                    count++;
                }
            }
        }
        return count;
    }

    static boolean retry(String id) {
        final String url;
        final String path;
        synchronized (LOCK) {
            Task old = TASKS.get(id);
            if (old == null || isActiveStatus(old.status) || old.url.isEmpty() || old.path.isEmpty()) return false;
            url = old.url;
            path = old.path;
            TASKS.remove(id);
        }
        Core.runAsync(() -> Http.download(url, new File(path), null, 3));
        return true;
    }

    static JSONObject snapshot() {
        JSONObject out = new JSONObject();
        synchronized (LOCK) {
            try {
                JSONArray tasks = new JSONArray();
                List<Task> copy = new ArrayList<>(TASKS.values());
                for (int i = copy.size() - 1; i >= 0; i--) tasks.put(copy.get(i).json());
                out.put("tasks", tasks);
                out.put("threads", Http.downloadThreads());
                out.put("summary", summaryLocked());
                out.put("time", System.currentTimeMillis());
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static JSONObject summaryLocked() {
        JSONObject o = new JSONObject();
        int active = 0, done = 0, failed = 0;
        long speed = 0L, bytes = 0L, total = 0L;
        try {
            for (Task t : TASKS.values()) {
                if (isActiveStatus(t.status)) {
                    active++;
                    speed += Math.max(0L, t.speed);
                    bytes += Math.max(0L, t.done);
                    if (t.total > 0) total += t.total;
                } else if ("done".equals(t.status)) {
                    done++;
                } else if ("error".equals(t.status) || "cancelled".equals(t.status)) {
                    failed++;
                }
            }
            o.put("active", active);
            o.put("done", done);
            o.put("failed", failed);
            o.put("speed", speed);
            o.put("bytes", bytes);
            o.put("total", total);
            o.put("percent", total > 0 ? Math.min(100, (int) (bytes * 100L / total)) : 0);
        } catch (Exception ignored) {}
        return o;
    }

    private static Segment segmentAt(Task t, int index) {
        if (index >= 0 && index < t.segments.size()) return t.segments.get(index);
        return t.segments.isEmpty() ? null : t.segments.get(0);
    }

    private static void closeConnectionsLocked(Task t) {
        List<HttpURLConnection> copy = new ArrayList<>(t.connections);
        t.connections.clear();
        for (HttpURLConnection c : copy) {
            try { c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private static boolean isActiveStatus(String status) {
        return "probing".equals(status) || "downloading".equals(status) || "cancelling".equals(status);
    }

    private static void trimLocked() {
        while (TASKS.size() > MAX_TASKS) {
            Iterator<Map.Entry<String, Task>> it = TASKS.entrySet().iterator();
            boolean removed = false;
            while (it.hasNext()) {
                Map.Entry<String, Task> e = it.next();
                if (!isActiveStatus(e.getValue().status)) {
                    it.remove();
                    removed = true;
                    break;
                }
            }
            if (!removed) break;
        }
    }

    private static void emitLocked(Task t, boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - t.lastEmit < EMIT_INTERVAL_MS) return;
        t.lastEmit = now;
        try { Core.emitObject("mc:downloadCenter", t.json()); } catch (Throwable ignored) {}
    }
}
