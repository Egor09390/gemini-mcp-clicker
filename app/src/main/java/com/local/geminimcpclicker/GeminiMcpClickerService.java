package com.local.geminimcpclicker;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.graphics.Rect;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class GeminiMcpClickerService extends AccessibilityService {

    private static final String TAG = "GeminiMcpClicker";
    private static final String TARGET_TEXT = "Разрешать всегда";
    private static final String SIBLING_1 = "Только сейчас";
    private static final String SIBLING_2 = "Не разрешать";

    // Потухшая кнопка: белый фон (maxBgLuma >= 245) И бледно-серый текст (minTextLuma >= 105)
    private static final int FADED_BG_LUMA = 245;
    private static final int FADED_MIN_TEXT_LUMA = 105;

    private static final int MAX_BURSTS = 35;
    private static final long ALIVE_CACHE_MS = 3000L;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean isClicking = new AtomicBoolean(false);

    private volatile long lastAliveCheck = 0L;
    private volatile boolean geminiAlive = false;

    private Process suProcess;
    private DataOutputStream suOut;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        AppState.serviceRunning = true;
        initRootShell();
        Log.i(TAG, "Service started");
        AppState.log("Служба Accessibility подключена");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || isClicking.get()) return;
        if (!AppState.isEnabled(this)) return;
        if (!isGeminiAliveCached()) return;

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;

        List<Rect> candidates = findCardButtons(root);
        if (candidates.isEmpty()) return;

        if (isClicking.compareAndSet(false, true)) {
            worker.execute(() -> {
                try {
                    processCandidates(candidates);
                } finally {
                    isClicking.set(false);
                }
            });
        }
    }

    private List<Rect> findCardButtons(AccessibilityNodeInfo root) {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int screenW = dm.widthPixels;
        int screenH = dm.heightPixels;

        List<Rect> anchors = new ArrayList<>();
        for (String aText : new String[]{SIBLING_1, SIBLING_2}) {
            List<AccessibilityNodeInfo> found = root.findAccessibilityNodeInfosByText(aText);
            if (found == null) continue;
            for (AccessibilityNodeInfo n : found) {
                Rect r = new Rect();
                n.getBoundsInScreen(r);
                if (!r.isEmpty()) anchors.add(r);
            }
        }

        List<AccessibilityNodeInfo> matches = root.findAccessibilityNodeInfosByText(TARGET_TEXT);
        List<Rect> result = new ArrayList<>();
        if (matches == null) return result;

        for (AccessibilityNodeInfo node : matches) {
            CharSequence cs = node.getText() != null ? node.getText() : node.getContentDescription();
            String txt = cs != null ? cs.toString().trim() : "";
            if (!txt.equalsIgnoreCase(TARGET_TEXT)) continue;

            AccessibilityNodeInfo target = node;
            AccessibilityNodeInfo cur = node;
            while (cur != null && !cur.isClickable()) {
                cur = cur.getParent();
            }
            if (cur != null) {
                Rect pRect = new Rect();
                cur.getBoundsInScreen(pRect);
                if (!pRect.isEmpty() && pRect.height() < screenH * 0.14f) {
                    target = cur;
                }
            }

            if (!target.isEnabled()) continue;

            Rect rect = new Rect();
            target.getBoundsInScreen(rect);
            if (rect.isEmpty() || rect.top < 0 || rect.bottom > screenH) continue;

            // Отсекаем правый пузырь ответа — кнопка карточки по центру экрана
            if (Math.abs(rect.centerX() - screenW / 2) > screenW * 0.14f) continue;

            // Проверяем, что выше есть «Только сейчас» или «Не разрешать»
            boolean hasSibling = false;
            for (Rect a : anchors) {
                int dy = rect.centerY() - a.centerY();
                int dx = Math.abs(rect.centerX() - a.centerX());
                if (dy >= 20 && dy <= screenH * 0.30f && dx <= screenW * 0.15f) {
                    hasSibling = true;
                    break;
                }
            }
            if (!hasSibling) continue;

            boolean dup = false;
            for (Rect existing : result) {
                if (Math.abs(existing.centerY() - rect.centerY()) < 20) {
                    dup = true;
                    break;
                }
            }
            if (!dup) result.add(rect);
        }

        // Сначала самая нижняя (свежая) карточка
        Collections.sort(result, (a, b) -> Integer.compare(b.bottom, a.bottom));
        return result;
    }

    private void processCandidates(List<Rect> candidates) {
        byte[] raw = captureScreenRaw();
        if (raw == null) return;

        Rect activeRect = null;
        for (Rect rect : candidates) {
            int[] state = analyzeButton(raw, rect);
            if (state != null) {
                Log.d(TAG, "Check " + rect + " bg=" + state[0] + " text=" + state[1]);
                if (!isFaded(state)) {
                    activeRect = rect;
                    break;
                }
            }
        }
        if (activeRect == null) return;

        int tapX = activeRect.centerX();
        int tapY = activeRect.centerY();
        int tapsPerBurst = AppState.getTapsPerBurst(this);
        Log.i(TAG, "Active button (" + tapX + "," + tapY + ") — clicking");
        AppState.log("Найдена активная кнопка (" + tapX + "," + tapY + ") — жму");
        AppState.incrementClicks(this);

        for (int burst = 1; burst <= MAX_BURSTS; burst++) {
            if (!AppState.isEnabled(this)) {
                AppState.log("Остановлено пользователем");
                break;
            }
            if (!isGeminiAliveNow()) break;

            byte[] frame = (burst == 1) ? raw : captureScreenRaw();
            if (frame != null) {
                int[] state = analyzeButton(frame, activeRect);
                if (state != null) {
                    Log.d(TAG, "Burst " + burst + ": bg=" + state[0] + " text=" + state[1]);
                }
                if (state == null || isFaded(state)) {
                    String msg = "Потухла на шаге " + burst + (state != null ? " (bg=" + state[0] + " txt=" + state[1] + ")" : "");
                    Log.i(TAG, msg);
                    AppState.log(msg);
                    break;
                }
            }

            AccessibilityNodeInfo curRoot = getRootInActiveWindow();
            if (curRoot != null) {
                boolean stillThere = false;
                for (Rect r : findCardButtons(curRoot)) {
                    if (Math.abs(r.centerY() - activeRect.centerY()) < 80) {
                        stillThere = true;
                        break;
                    }
                }
                if (!stillThere) {
                    Log.i(TAG, "Button gone on burst " + burst + " — stop");
                    AppState.log("Кнопка исчезла на шаге " + burst);
                    break;
                }
            }

            tapBurstRoot(tapX, tapY, tapsPerBurst);
            try {
                Thread.sleep(90);
            } catch (InterruptedException ignored) {
                break;
            }
        }
    }

    private boolean isFaded(int[] state) {
        return state[0] >= FADED_BG_LUMA && state[1] >= FADED_MIN_TEXT_LUMA;
    }

    private int[] analyzeButton(byte[] bytes, Rect rect) {
        if (bytes.length < 24) return null;
        ByteBuffer bb = ByteBuffer.wrap(bytes, 0, 8).order(ByteOrder.LITTLE_ENDIAN);
        int w = bb.getInt();
        int h = bb.getInt();
        if (w <= 0 || h <= 0) return null;

        int header = bytes.length - (w * h * 4);
        if (header < 12 || header > 64) return null;

        int bw = rect.width();
        int bh = rect.height();

        int[][] bgPts = {
            {rect.centerX(), rect.top + Math.max(2, (int) (bh * 0.12f))},
            {rect.centerX(), rect.bottom - Math.max(2, (int) (bh * 0.12f))},
            {rect.left + Math.max(4, (int) (bw * 0.10f)), rect.centerY()},
            {rect.right - Math.max(4, (int) (bw * 0.10f)), rect.centerY()}
        };
        int maxBg = -1;
        for (int[] p : bgPts) {
            int l = lumaAt(bytes, header, w, h, p[0], p[1]);
            if (l > maxBg) maxBg = l;
        }
        if (maxBg < 0) return null;

        int xStart = Math.max(0, rect.left + (int) (bw * 0.15f));
        int xEnd = Math.min(w - 1, rect.right - (int) (bw * 0.15f));
        int yStart = Math.max(0, rect.top + (int) (bh * 0.25f));
        int yEnd = Math.min(h - 1, rect.bottom - (int) (bh * 0.25f));
        int minText = 255;

        for (int y = yStart; y <= yEnd; y += 2) {
            for (int x = xStart; x <= xEnd; x += 2) {
                int l = lumaAt(bytes, header, w, h, x, y);
                if (l >= 0 && l < minText) minText = l;
            }
        }
        return new int[]{maxBg, minText};
    }

    private int lumaAt(byte[] bytes, int header, int w, int h, int x, int y) {
        if (x < 0 || x >= w || y < 0 || y >= h) return -1;
        int off = header + (y * w + x) * 4;
        if (off + 2 >= bytes.length) return -1;
        int r = bytes[off] & 0xFF;
        int g = bytes[off + 1] & 0xFF;
        int b = bytes[off + 2] & 0xFF;
        return (r + g + b) / 3;
    }

    private byte[] captureScreenRaw() {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", "screencap"});
            ByteArrayOutputStream out = new ByteArrayOutputStream(8 * 1024 * 1024);
            InputStream in = p.getInputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            p.waitFor();
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    private boolean isGeminiAliveCached() {
        long now = System.currentTimeMillis();
        if (now - lastAliveCheck > ALIVE_CACHE_MS) {
            lastAliveCheck = now;
            geminiAlive = isGeminiAliveNow();
            AppState.lastGeminiAlive = geminiAlive;
        }
        return geminiAlive;
    }

    public static boolean isGeminiAliveNow() {
        try {
            String cmd = "dumpsys activity activities 2>/dev/null | grep -qiE 'apps\\.bard|robin|gemini'";
            Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private synchronized void initRootShell() {
        try {
            if (suProcess != null) suProcess.destroy();
            suProcess = Runtime.getRuntime().exec("su");
            suOut = new DataOutputStream(suProcess.getOutputStream());
        } catch (Exception e) {
            Log.e(TAG, "su init failed", e);
            AppState.log("Ошибка su: нет рут-доступа");
        }
    }

    private synchronized void tapBurstRoot(int x, int y, int count) {
        try {
            if (suOut == null) initRootShell();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < count; i++) {
                sb.append("input tap ").append(x).append(' ').append(y).append('\n');
            }
            suOut.writeBytes(sb.toString());
            suOut.flush();
        } catch (Exception e) {
            initRootShell();
        }
    }

    @Override
    public void onInterrupt() {}

    @Override
    public boolean onUnbind(Intent intent) {
        AppState.serviceRunning = false;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        AppState.serviceRunning = false;
        super.onDestroy();
        try {
            if (suOut != null) suOut.close();
        } catch (Exception ignored) {}
        if (suProcess != null) suProcess.destroy();
        worker.shutdownNow();
    }
}
