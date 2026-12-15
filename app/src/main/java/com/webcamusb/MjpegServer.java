package com.webcamusb;

import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicInteger;

/** Servidor HTTP minimo (apenas loopback) que serve MJPEG. */
public class MjpegServer extends Thread {

    private final int port;
    private ServerSocket ss;
    private volatile boolean running = true;

    private final AtomicInteger clients = new AtomicInteger(0);
    private final Object lock = new Object();
    private byte[] frame;
    private long seq = 0;

    public MjpegServer(int port) {
        this.port = port;
        setName("mjpeg-accept");
    }

    public void publish(byte[] jpeg) {
        synchronized (lock) {
            frame = jpeg;
            seq++;
            lock.notifyAll();
        }
    }

    /** Quantidade de PCs assistindo o stream agora. */
    public int getClients() { return clients.get(); }

    public void shutdown() {
        running = false;
        try { if (ss != null) ss.close(); } catch (IOException e) { }
        synchronized (lock) { lock.notifyAll(); }
    }

    @Override
    public void run() {
        IOException last = null;
        for (int i = 0; i < 20 && running; i++) {
            try {
                ServerSocket t = new ServerSocket();
                t.setReuseAddress(true);
                t.bind(new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 8);
                ss = t;
                break;
            } catch (IOException e) {
                last = e;
                try { Thread.sleep(500); } catch (InterruptedException ie) { return; }
            }
        }
        if (ss == null) {
            Log.e("WebcamUSB", "Falha ao abrir a porta " + port, last);
            return;
        }
        Log.i("WebcamUSB", "Servidor ouvindo em 127.0.0.1:" + port);
        while (running) {
            try {
                final Socket s = ss.accept();
                Thread t = new Thread(new Runnable() {
                    public void run() { handle(s); }
                });
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (!running) return;
            }
        }
    }

    private String readRequestLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        String first = null;
        int c, prev = 0, lineLen = 0;
        int total = 0;
        while ((c = in.read()) != -1 && total++ < 8192) {
            if (c == '\n') {
                if (first == null) first = sb.toString().trim();
                if (lineLen <= 1) break; // linha vazia = fim dos headers
                lineLen = 0;
                sb.setLength(0);
            } else {
                if (first == null) sb.append((char) c);
                lineLen++;
            }
            prev = c;
        }
        return first;
    }

    private void handle(Socket s) {
        try {
            s.setTcpNoDelay(true);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            String req = readRequestLine(in);
            if (req == null) { s.close(); return; }
            String[] parts = req.split(" ");
            String path = parts.length > 1 ? parts[1] : "/";
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);

            if (path.equals("/video") || path.equals("/stream") || path.equals("/mjpeg")) {
                clients.incrementAndGet();
                try {
                    streamMjpeg(out);
                } finally {
                    clients.decrementAndGet();
                }
            } else if (path.equals("/snapshot.jpg") || path.equals("/snapshot")) {
                byte[] f = waitFrame(-1, 5000);
                if (f == null) {
                    writeText(out, "503 Service Unavailable", "text/plain", "sem frame\n");
                } else {
                    String h = "HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: "
                            + f.length + "\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n";
                    out.write(h.getBytes("US-ASCII"));
                    out.write(f);
                    out.flush();
                }
            } else {
                String html = "<!doctype html><html><head><meta charset=utf-8><title>Webcam USB</title>"
                        + "<style>html,body{margin:0;background:#000;height:100%}"
                        + "img{width:100%;height:100%;object-fit:contain}</style></head>"
                        + "<body><img src=\"/video\"></body></html>";
                writeText(out, "200 OK", "text/html; charset=utf-8", html);
            }
        } catch (IOException e) {
            Log.i("WebcamUSB", "Cliente desconectou: " + e.getMessage());
        } finally {
            try { s.close(); } catch (IOException e) { }
        }
    }

    private void writeText(OutputStream out, String status, String type, String body) throws IOException {
        byte[] b = body.getBytes("UTF-8");
        String h = "HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: "
                + b.length + "\r\nConnection: close\r\n\r\n";
        out.write(h.getBytes("US-ASCII"));
        out.write(b);
        out.flush();
    }

    /** Espera um frame com seq > last. Retorna null no timeout sem frame algum. */
    private byte[] lastSeen;
    private byte[] waitFrame(long lastSeq, long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        synchronized (lock) {
            while (running && (frame == null || seq <= lastSeq)) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) break;
                try { lock.wait(left); } catch (InterruptedException e) { return null; }
            }
            return frame;
        }
    }

    private void streamMjpeg(OutputStream out) throws IOException {
        String h = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n"
                + "Cache-Control: no-cache, no-store\r\nPragma: no-cache\r\nConnection: close\r\n\r\n";
        out.write(h.getBytes("US-ASCII"));
        long last = -1;
        while (running) {
            byte[] f;
            long mySeq;
            synchronized (lock) {
                long end = System.currentTimeMillis() + 5000;
                while (running && (frame == null || seq <= last)) {
                    long left = end - System.currentTimeMillis();
                    if (left <= 0) break;
                    try { lock.wait(left); } catch (InterruptedException e) { return; }
                }
                f = frame;
                mySeq = seq;
            }
            if (f == null) continue;
            last = mySeq;
            String ph = "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + f.length + "\r\n\r\n";
            out.write(ph.getBytes("US-ASCII"));
            out.write(f);
            out.write("\r\n".getBytes("US-ASCII"));
            out.flush();
        }
    }
}
