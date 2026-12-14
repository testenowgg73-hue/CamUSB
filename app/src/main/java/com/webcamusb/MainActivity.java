package com.webcamusb;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.YuvImage;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.hardware.Camera;
import android.os.Bundle;
import android.os.Handler;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Webcam USB: transmite a camera do tablet como MJPEG em http://127.0.0.1:8080
 * (somente loopback). O PC acessa via: adb forward tcp:8080 tcp:8080
 */
public class MainActivity extends Activity implements SurfaceHolder.Callback, Camera.PreviewCallback {

    static final int PORT = 8080;

    // cores
    static final int C_BG = 0xFF000000;
    static final int C_PANEL = 0xCC14161F;
    static final int C_BTN = 0xFF2A2F3F;
    static final int C_BTN_PRESSED = 0xFF4F8CFF;
    static final int C_TEXT = 0xFFFFFFFF;
    static final int C_MUTED = 0xFF9AA3B8;
    static final int C_GREEN = 0xFF3DDC84;
    static final int C_ORANGE = 0xFFFFB020;
    static final int C_RED = 0xFFFF5252;

    private Camera camera;
    private int camId = 0;
    private boolean surfaceReady = false;
    private SurfaceHolder holder;

    // UI
    private float density;
    private FrameLayout root;
    private SurfaceView surfaceView;
    private View dot;
    private TextView tvInfo, tvConn, tvHint;
    private Button btnCam, btnRot, btnMirror, btnRes, btnQual;
    private LinearLayout topBar, bottomBar;
    private boolean overlayVisible = true;
    private final Handler handler = new Handler();

    private volatile String error = null;
    private int rotation = 0;      // 0, 90, 180, 270 (aplicado ao stream)
    private boolean mirror = false;
    private int quality = 75;
    private int sizeIndex = -1;
    private List<Camera.Size> sizes = new ArrayList<Camera.Size>();
    private int curW, curH;
    private int dispOrientation = 0;

    private MjpegServer server;

    // thread de codificacao
    private final Object encLock = new Object();
    private byte[] pending;
    private int pendW, pendH;
    private volatile boolean running = true;
    private Thread encThread;
    private long fpsStart = 0;
    private int fpsCount = 0;
    private volatile String fpsText = "";
    private volatile long lastFrameTime = 0;

    private final Runnable ticker = new Runnable() {
        public void run() {
            refreshUi();
            handler.postDelayed(this, 1000);
        }
    };

    private int dp(int v) { return (int) (v * density + 0.5f); }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        density = getResources().getDisplayMetrics().density;

        root = new FrameLayout(this);
        root.setBackgroundColor(C_BG);

        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(this);
        surfaceView.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { toggleOverlay(); }
        });
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));

        buildTopBar();
        buildBottomBar();
        setContentView(root);

        server = new MjpegServer(PORT);
        server.start();

        encThread = new Thread(new Runnable() {
            public void run() { encodeLoop(); }
        });
        encThread.start();
    }

    // ---------------- interface ----------------

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private void buildTopBar() {
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundDrawable(rounded(C_PANEL, 14));
        topBar.setPadding(dp(14), dp(10), dp(16), dp(10));

        dot = new View(this);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(C_ORANGE);
        dot.setBackgroundDrawable(d);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(12), dp(12));
        dlp.setMargins(0, 0, dp(10), 0);
        topBar.addView(dot, dlp);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        title.setText("Webcam USB");
        title.setTextColor(C_TEXT);
        title.setTextSize(16);
        title.setTypeface(null, Typeface.BOLD);
        texts.addView(title);

        tvConn = new TextView(this);
        tvConn.setTextColor(C_TEXT);
        tvConn.setTextSize(13);
        texts.addView(tvConn);

        tvInfo = new TextView(this);
        tvInfo.setTextColor(C_MUTED);
        tvInfo.setTextSize(12);
        texts.addView(tvInfo);

        topBar.addView(texts);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.LEFT);
        lp.setMargins(dp(16), dp(16), 0, 0);
        root.addView(topBar, lp);
    }

    private void buildBottomBar() {
        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setBackgroundDrawable(rounded(C_PANEL, 18));
        bottomBar.setPadding(dp(12), dp(12), dp(12), dp(10));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        btnCam = makeButton("Trocar camera", new View.OnClickListener() {
            public void onClick(View v) { switchCamera(); }
        });
        btnRot = makeButton("Girar", new View.OnClickListener() {
            public void onClick(View v) { rotation = (rotation + 90) % 360; refreshUi(); }
        });
        btnMirror = makeButton("Espelhar", new View.OnClickListener() {
            public void onClick(View v) { mirror = !mirror; refreshUi(); }
        });
        btnRes = makeButton("Resolucao", new View.OnClickListener() {
            public void onClick(View v) { nextSize(); }
        });
        btnQual = makeButton("Qualidade", new View.OnClickListener() {
            public void onClick(View v) {
                quality = quality >= 90 ? 45 : quality + 15;
                refreshUi();
            }
        });
        row.addView(btnCam);
        row.addView(btnRot);
        row.addView(btnMirror);
        row.addView(btnRes);
        row.addView(btnQual);
        bottomBar.addView(row);

        tvHint = new TextView(this);
        tvHint.setTextColor(C_MUTED);
        tvHint.setTextSize(12);
        tvHint.setGravity(Gravity.CENTER);
        tvHint.setPadding(0, dp(8), 0, 0);
        tvHint.setText("No PC: adb forward tcp:" + PORT + " tcp:" + PORT
                + "   →   http://localhost:" + PORT + "/      (toque na imagem para ocultar os controles)");
        bottomBar.addView(tvHint);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lp.setMargins(dp(16), 0, dp(16), dp(16));
        root.addView(bottomBar, lp);
    }

    private Button makeButton(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(C_TEXT);
        b.setTextSize(13);
        b.setTypeface(null, Typeface.BOLD);
        b.setSingleLine(true);
        b.setPadding(dp(14), dp(10), dp(14), dp(10));
        StateListDrawable sl = new StateListDrawable();
        sl.addState(new int[]{android.R.attr.state_pressed}, rounded(C_BTN_PRESSED, 12));
        sl.addState(new int[]{}, rounded(C_BTN, 12));
        b.setBackgroundDrawable(sl);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
        lp.setMargins(dp(4), 0, dp(4), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private void toggleOverlay() {
        overlayVisible = !overlayVisible;
        int v = overlayVisible ? View.VISIBLE : View.GONE;
        topBar.setVisibility(v);
        bottomBar.setVisibility(v);
    }

    private void setDotColor(int color) {
        ((GradientDrawable) dot.getBackground()).setColor(color);
        dot.invalidate();
    }

    /** Atualiza textos/indicadores. Pode ser chamado de qualquer thread. */
    private void refreshUi() {
        runOnUiThread(new Runnable() {
            public void run() { applyUi(); }
        });
    }

    private void applyUi() {
        if (tvConn == null) return;
        int clients = server != null ? server.getClients() : 0;
        boolean live = System.currentTimeMillis() - lastFrameTime < 2500;

        if (error != null) {
            setDotColor(C_RED);
            tvConn.setText(error);
            tvInfo.setText("");
        } else if (!live) {
            setDotColor(C_ORANGE);
            tvConn.setText("Iniciando camera...");
            tvInfo.setText("");
        } else if (clients > 0) {
            setDotColor(C_GREEN);
            tvConn.setText("PC conectado");
            tvInfo.setText(curW + "x" + curH + "  •  " + fpsText);
        } else {
            setDotColor(C_ORANGE);
            tvConn.setText("Aguardando o PC");
            tvInfo.setText(curW + "x" + curH + "  •  porta " + PORT);
        }

        btnRot.setText("Girar " + rotation + "°");
        btnMirror.setText(mirror ? "Espelho: sim" : "Espelho: nao");
        btnRes.setText(curW > 0 ? curW + "x" + curH : "Resolucao");
        btnQual.setText("Qualidade " + quality + "%");
    }

    /** Ajusta a area do preview para manter a proporcao da imagem (sem esticar). */
    private void fitPreview() {
        runOnUiThread(new Runnable() {
            public void run() {
                int rw = root.getWidth(), rh = root.getHeight();
                if (rw == 0 || rh == 0 || curW == 0 || curH == 0) return;
                boolean swap = dispOrientation == 90 || dispOrientation == 270;
                float aspect = swap ? (float) curH / curW : (float) curW / curH;
                int w = rw, h = (int) (rw / aspect);
                if (h > rh) { h = rh; w = (int) (rh * aspect); }
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h, Gravity.CENTER);
                surfaceView.setLayoutParams(lp);
            }
        });
    }

    // ---------------- ciclo de vida / camera ----------------

    @Override
    protected void onResume() {
        super.onResume();
        handler.post(ticker);
        if (surfaceReady) openCamera();
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(ticker);
        closeCamera();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        running = false;
        synchronized (encLock) { encLock.notifyAll(); }
        if (server != null) server.shutdown();
        super.onDestroy();
    }

    public void surfaceCreated(SurfaceHolder h) {
        holder = h;
        surfaceReady = true;
        openCamera();
    }

    public void surfaceChanged(SurfaceHolder h, int format, int w, int hh) { }

    public void surfaceDestroyed(SurfaceHolder h) {
        surfaceReady = false;
        closeCamera();
    }

    private void openCamera() {
        closeCamera();
        try {
            int n = Camera.getNumberOfCameras();
            if (n == 0) { error = "Nenhuma camera encontrada"; refreshUi(); return; }
            if (camId >= n) camId = 0;
            camera = Camera.open(camId);
            Camera.Parameters p = camera.getParameters();

            sizes.clear();
            List<Camera.Size> all = p.getSupportedPreviewSizes();
            for (Camera.Size s : all) {
                if (s.width <= 1280 && s.width % 2 == 0 && s.height % 2 == 0) sizes.add(s);
            }
            if (sizes.isEmpty()) sizes.addAll(all);
            if (sizeIndex < 0 || sizeIndex >= sizes.size()) {
                // padrao: o mais proximo de 640x480
                int best = 0; long bestD = Long.MAX_VALUE;
                for (int i = 0; i < sizes.size(); i++) {
                    Camera.Size s = sizes.get(i);
                    long d = Math.abs(s.width - 640) + Math.abs(s.height - 480);
                    if (d < bestD) { bestD = d; best = i; }
                }
                sizeIndex = best;
            }
            Camera.Size sz = sizes.get(sizeIndex);
            p.setPreviewSize(sz.width, sz.height);
            p.setPreviewFormat(ImageFormat.NV21);
            List<String> fm = p.getSupportedFocusModes();
            if (fm != null && fm.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
            }
            camera.setParameters(p);
            curW = sz.width; curH = sz.height;

            dispOrientation = displayOrientation();
            camera.setDisplayOrientation(dispOrientation);
            camera.setPreviewDisplay(holder);
            camera.setPreviewCallback(this);
            camera.startPreview();
            error = null;
            fitPreview();
            refreshUi();
        } catch (Exception e) {
            error = "Erro ao abrir a camera";
            closeCamera();
            refreshUi();
        }
    }

    private int displayOrientation() {
        Camera.CameraInfo info = new Camera.CameraInfo();
        Camera.getCameraInfo(camId, info);
        int rot = getWindowManager().getDefaultDisplay().getRotation();
        int degrees = rot * 90;
        if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
            return (360 - ((info.orientation + degrees) % 360)) % 360;
        }
        return (info.orientation - degrees + 360) % 360;
    }

    private void closeCamera() {
        if (camera != null) {
            try { camera.setPreviewCallback(null); } catch (Exception e) { }
            try { camera.stopPreview(); } catch (Exception e) { }
            try { camera.release(); } catch (Exception e) { }
            camera = null;
        }
    }

    private void switchCamera() {
        int n = Camera.getNumberOfCameras();
        if (n < 2) { error = "Este tablet so tem uma camera"; refreshUi(); return; }
        camId = (camId + 1) % n;
        sizeIndex = -1;
        openCamera();
    }

    private void nextSize() {
        if (sizes.isEmpty()) return;
        sizeIndex = (sizeIndex + 1) % sizes.size();
        openCamera();
    }

    public void onPreviewFrame(byte[] data, Camera cam) {
        synchronized (encLock) {
            pending = data;
            pendW = curW;
            pendH = curH;
            encLock.notifyAll();
        }
    }

    // ---------------- codificacao ----------------

    private void encodeLoop() {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(128 * 1024);
        while (running) {
            byte[] data; int w, h;
            synchronized (encLock) {
                while (running && pending == null) {
                    try { encLock.wait(); } catch (InterruptedException e) { return; }
                }
                if (!running) return;
                data = pending; w = pendW; h = pendH;
                pending = null;
            }
            try {
                if (data.length < w * h * 3 / 2) continue;
                int rot = rotation;
                if (rot != 0) {
                    byte[] out = new byte[data.length];
                    rotateNV21(data, out, w, h, rot);
                    data = out;
                    if (rot == 90 || rot == 270) { int t = w; w = h; h = t; }
                }
                if (mirror) flipH(data, w, h);
                YuvImage img = new YuvImage(data, ImageFormat.NV21, w, h, null);
                bos.reset();
                img.compressToJpeg(new Rect(0, 0, w, h), quality, bos);
                server.publish(bos.toByteArray());

                long now = System.currentTimeMillis();
                lastFrameTime = now;
                fpsCount++;
                if (fpsStart == 0) fpsStart = now;
                if (now - fpsStart >= 1000) {
                    fpsText = (fpsCount * 1000 / (now - fpsStart)) + " fps";
                    fpsCount = 0; fpsStart = now;
                }
            } catch (Throwable t) {
                // ignora frame ruim
            }
        }
    }

    static void rotateNV21(byte[] src, byte[] dst, int w, int h, int rot) {
        int fs = w * h;
        int w2 = w / 2, h2 = h / 2;
        if (rot == 180) {
            for (int i = 0; i < fs; i++) dst[fs - 1 - i] = src[i];
            int n = w2 * h2;
            for (int i = 0; i < n; i++) {
                int s = fs + i * 2;
                int d = fs + (n - 1 - i) * 2;
                dst[d] = src[s]; dst[d + 1] = src[s + 1];
            }
        } else if (rot == 90) {
            for (int y = 0; y < h; y++)
                for (int x = 0; x < w; x++)
                    dst[x * h + (h - 1 - y)] = src[y * w + x];
            for (int y = 0; y < h2; y++)
                for (int x = 0; x < w2; x++) {
                    int s = fs + (y * w2 + x) * 2;
                    int d = fs + (x * h2 + (h2 - 1 - y)) * 2;
                    dst[d] = src[s]; dst[d + 1] = src[s + 1];
                }
        } else { // 270
            for (int y = 0; y < h; y++)
                for (int x = 0; x < w; x++)
                    dst[(w - 1 - x) * h + y] = src[y * w + x];
            for (int y = 0; y < h2; y++)
                for (int x = 0; x < w2; x++) {
                    int s = fs + (y * w2 + x) * 2;
                    int d = fs + ((w2 - 1 - x) * h2 + y) * 2;
                    dst[d] = src[s]; dst[d + 1] = src[s + 1];
                }
        }
    }

    static void flipH(byte[] a, int w, int h) {
        for (int y = 0; y < h; y++) {
            int o = y * w;
            for (int i = 0, j = w - 1; i < j; i++, j--) {
                byte t = a[o + i]; a[o + i] = a[o + j]; a[o + j] = t;
            }
        }
        int fs = w * h, w2 = w / 2;
        for (int y = 0; y < h / 2; y++) {
            int o = fs + y * w;
            for (int i = 0, j = w2 - 1; i < j; i++, j--) {
                int p = o + i * 2, q = o + j * 2;
                byte t0 = a[p], t1 = a[p + 1];
                a[p] = a[q]; a[p + 1] = a[q + 1];
                a[q] = t0; a[q + 1] = t1;
            }
        }
    }
}
