package com.webcamusb;

import android.app.Activity;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.Camera;
import android.os.Bundle;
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

    private Camera camera;
    private int camId = 0;
    private boolean surfaceReady = false;
    private SurfaceHolder holder;
    private TextView status;

    private int rotation = 0;      // 0, 90, 180, 270 (aplicado ao stream)
    private boolean mirror = false;
    private int quality = 75;
    private int sizeIndex = -1;
    private List<Camera.Size> sizes = new ArrayList<Camera.Size>();
    private int curW, curH;

    private MjpegServer server;

    // thread de codificacao
    private final Object encLock = new Object();
    private byte[] pending;
    private int pendW, pendH;
    private volatile boolean running = true;
    private Thread encThread;
    private long fpsStart = 0;
    private int fpsCount = 0;
    private String fpsText = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);

        FrameLayout root = new FrameLayout(this);
        SurfaceView sv = new SurfaceView(this);
        sv.getHolder().addCallback(this);
        root.addView(sv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(0xAA000000);

        status = new TextView(this);
        status.setTextColor(0xFFFFFFFF);
        status.setTextSize(14);
        status.setPadding(16, 8, 16, 4);
        panel.addView(status);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(makeButton("Trocar camera", new View.OnClickListener() {
            public void onClick(View v) { switchCamera(); }
        }));
        row.addView(makeButton("Girar", new View.OnClickListener() {
            public void onClick(View v) { rotation = (rotation + 90) % 360; updateStatus(); }
        }));
        row.addView(makeButton("Espelhar", new View.OnClickListener() {
            public void onClick(View v) { mirror = !mirror; updateStatus(); }
        }));
        row.addView(makeButton("Resolucao", new View.OnClickListener() {
            public void onClick(View v) { nextSize(); }
        }));
        row.addView(makeButton("Qualidade", new View.OnClickListener() {
            public void onClick(View v) {
                quality = quality >= 90 ? 40 : quality + 15;
                if (quality > 90) quality = 90;
                updateStatus();
            }
        }));
        panel.addView(row);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        root.addView(panel, lp);
        setContentView(root);

        server = new MjpegServer(PORT);
        server.start();

        encThread = new Thread(new Runnable() {
            public void run() { encodeLoop(); }
        });
        encThread.start();
    }

    private Button makeButton(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(l);
        b.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return b;
    }

    // ---------------- camera ----------------

    @Override
    protected void onResume() {
        super.onResume();
        if (surfaceReady) openCamera();
    }

    @Override
    protected void onPause() {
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
            if (n == 0) { setStatus("Nenhuma camera encontrada."); return; }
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

            camera.setDisplayOrientation(displayOrientation());
            camera.setPreviewDisplay(holder);
            camera.setPreviewCallback(this);
            camera.startPreview();
            updateStatus();
        } catch (Exception e) {
            setStatus("Erro ao abrir camera: " + e);
            closeCamera();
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
        if (n < 2) { setStatus("Este tablet so tem uma camera."); return; }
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

                fpsCount++;
                long now = System.currentTimeMillis();
                if (fpsStart == 0) fpsStart = now;
                if (now - fpsStart >= 1000) {
                    fpsText = (fpsCount * 1000 / (now - fpsStart)) + " fps";
                    fpsCount = 0; fpsStart = now;
                    updateStatus();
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

    // ---------------- status ----------------

    private void setStatus(final String s) {
        runOnUiThread(new Runnable() {
            public void run() { status.setText(s); }
        });
    }

    private void updateStatus() {
        setStatus("Servindo em localhost:" + PORT + "  |  " + curW + "x" + curH
                + "  rot " + rotation + (mirror ? "  espelhado" : "")
                + "  q" + quality + "  " + fpsText
                + "\nNo PC: adb forward tcp:" + PORT + " tcp:" + PORT
                + "  ->  http://localhost:" + PORT + "/");
    }
}
