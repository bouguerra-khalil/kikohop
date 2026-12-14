package local.yt2st;

import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.util.LruCache;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Thumbnail + title of a YouTube video for the hopping screen (HopScreen), fetched in the background
 * and kept in a small in-memory LRU cache.
 *
 * Thumbnail: hqdefault.jpg (480x360, always exists, letterboxed for 16:9 videos) and maxresdefault.jpg
 * (1280x720, missing for some videos: 404 with a 120x90 placeholder body) are fetched in parallel. The
 * first good one is delivered at once; maxres replaces hqdefault when it arrives. Both are cropped to 16:9.
 * Title/channel: YouTube oEmbed (public, no key): {"title":..., "author_name":..., ...}.
 */
final class ThumbCache {
    interface Listener {
        /** Main thread. {@code best} = the maxres image (no better one will follow). */
        void onThumb(String id, Thumb t);
        /** Main thread. */
        void onMeta(String id, Meta m);
    }

    static final class Thumb {
        final Bitmap card;      // 16:9, at most ~half the screen width
        final Bitmap backdrop;  // tiny blurred 16:9 copy for the full-screen background
        final boolean best;
        Thumb(Bitmap card, Bitmap backdrop, boolean best) { this.card = card; this.backdrop = backdrop; this.best = best; }
    }

    static final class Meta {
        final String title, author;
        Meta(String title, String author) { this.title = title; this.author = author; }
    }

    private static final int CONNECT_MS = 2000, READ_MS = 2500;
    private static final int BACKDROP_W = 64, BACKDROP_H = 36;

    private static final LruCache<String, Thumb> thumbs = new LruCache<String, Thumb>(16 * 1024 * 1024) {
        @Override protected int sizeOf(String k, Thumb t) {
            return t.card.getByteCount() + t.backdrop.getByteCount();
        }
    };
    private static final LruCache<String, Meta> metas = new LruCache<>(48);
    /** Videos without maxresdefault.jpg (404): do not ask again. */
    private static final LruCache<String, Boolean> noMaxres = new LruCache<>(64);

    private static final ExecutorService pool = Executors.newFixedThreadPool(3, r -> {
        Thread t = new Thread(r, "kh-thumb");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    static Thumb cachedThumb(String id) { return thumbs.get(id); }
    static Meta cachedMeta(String id) { return metas.get(id); }

    /** Fetches whatever is not cached yet; results arrive on {@code main}. */
    static void load(String id, Handler main, Listener l) {
        Thumb have = thumbs.get(id);
        if (have == null) pool.execute(() -> fetchThumb(id, "hqdefault", false, main, l));
        if ((have == null || !have.best) && noMaxres.get(id) == null) {
            pool.execute(() -> fetchThumb(id, "maxresdefault", true, main, l));
        }
        if (metas.get(id) == null) pool.execute(() -> fetchMeta(id, main, l));
    }

    private static void fetchThumb(String id, String name, boolean best, Handler main, Listener l) {
        try {
            byte[] b = get("https://i.ytimg.com/vi/" + id + "/" + name + ".jpg");
            if (b == null) { if (best) noMaxres.put(id, Boolean.TRUE); return; }
            Bitmap src = BitmapFactory.decodeByteArray(b, 0, b.length);
            if (src == null) return;
            Bitmap card = crop16x9(src);
            int maxW = Math.max(480, Resources.getSystem().getDisplayMetrics().widthPixels / 2);
            if (card.getWidth() > maxW) {
                card = Bitmap.createScaledBitmap(card, maxW, Math.round(maxW * 9f / 16f), true);
            }
            Thumb t;
            synchronized (ThumbCache.class) {
                Thumb have = thumbs.get(id);
                if (have != null && (have.best || !best)) return;   // already as good or better
                t = new Thumb(card, blur(card), best);
                thumbs.put(id, t);
            }
            final Thumb out = t;
            main.post(() -> l.onThumb(id, out));
        } catch (Throwable e) {
            if (!best) Status.event("hopping screen: no thumbnail (" + e.getClass().getSimpleName() + ")");
        }
    }

    private static void fetchMeta(String id, Handler main, Listener l) {
        try {
            byte[] b = get("https://www.youtube.com/oembed?format=json&url="
                    + "https%3A%2F%2Fwww.youtube.com%2Fwatch%3Fv%3D" + id);
            if (b == null) return;
            JSONObject o = new JSONObject(new String(b, "UTF-8"));
            Meta m = new Meta(o.optString("title", "").trim(), o.optString("author_name", "").trim());
            if (m.title.isEmpty()) return;
            metas.put(id, m);
            main.post(() -> l.onMeta(id, m));
        } catch (Throwable ignored) {}
    }

    /** Body of a 200 response, or null (404 etc.). */
    private static byte[] get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(CONNECT_MS);
        c.setReadTimeout(READ_MS);
        c.setInstanceFollowRedirects(true);
        try {
            if (c.getResponseCode() != 200) return null;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
                byte[] buf = new byte[16 * 1024];
                for (int n; (n = in.read(buf)) > 0; ) {
                    out.write(buf, 0, n);
                    if (out.size() > 4 * 1024 * 1024) return null;   // not a thumbnail
                }
                return out.toByteArray();
            }
        } finally {
            c.disconnect();
        }
    }

    /** Centre-crop to 16:9 (removes hqdefault's letterbox bars). */
    private static Bitmap crop16x9(Bitmap s) {
        int w = s.getWidth(), h = s.getHeight();
        int th = Math.round(w * 9f / 16f);
        if (Math.abs(th - h) <= 2) return s;
        if (th < h) return Bitmap.createBitmap(s, 0, (h - th) / 2, w, th);
        int tw = Math.round(h * 16f / 9f);
        return Bitmap.createBitmap(s, (w - tw) / 2, 0, tw, h);
    }

    /** Tiny, soft copy: downscale + a few box-blur passes (works on every API level). */
    private static Bitmap blur(Bitmap card) {
        Bitmap small = Bitmap.createScaledBitmap(card, BACKDROP_W, BACKDROP_H, true);
        int w = BACKDROP_W, h = BACKDROP_H;
        int[] px = new int[w * h], tmp = new int[w * h];
        small.getPixels(px, 0, w, 0, 0, w, h);
        for (int pass = 0; pass < 3; pass++) {
            boxBlur(px, tmp, w, h, 2, true);
            boxBlur(tmp, px, w, h, 2, false);
        }
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out.setPixels(px, 0, w, 0, 0, w, h);
        return out;
    }

    private static void boxBlur(int[] in, int[] out, int w, int h, int r, boolean horizontal) {
        int lines = horizontal ? h : w, len = horizontal ? w : h;
        for (int line = 0; line < lines; line++) {
            for (int i = 0; i < len; i++) {
                int rs = 0, gs = 0, bs = 0, n = 0;
                for (int k = -r; k <= r; k++) {
                    int j = Math.min(len - 1, Math.max(0, i + k));
                    int p = horizontal ? in[line * w + j] : in[j * w + line];
                    rs += (p >> 16) & 0xFF; gs += (p >> 8) & 0xFF; bs += p & 0xFF; n++;
                }
                int o = horizontal ? line * w + i : i * w + line;
                out[o] = 0xFF000000 | ((rs / n) << 16) | ((gs / n) << 8) | (bs / n);
            }
        }
    }

    private ThumbCache() {}
}
