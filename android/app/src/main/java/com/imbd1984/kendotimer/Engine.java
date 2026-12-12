package com.imbd1984.kendotimer;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;
import android.os.Process;

/**
 * 소리 엔진.
 * - 스피커: 저지연 AudioTrack에 계속 무음을 흘려 두고, 정해진 "재생 시각"에 맞춰 삐 소리를 끼워 넣음
 * - 마이크: 가공 없는 원음(UNPROCESSED, 없으면 음성 인식용 소스)으로 받아 감지기에 넘김
 * - 시각: 두 장치의 하드웨어 타임스탬프(AudioTimestamp)로 "실제로 소리가 나온/들어온 순간"을 계산
 * 모든 시각은 System.nanoTime() 기준 초.
 */
final class Engine {
    interface Listener { void onEvent(String json); }

    private final Context ctx;
    private final Listener listener;

    final int sr;
    private final int blk;
    Detector det;

    private AudioRecord rec;
    private AudioTrack trk;
    private Thread inThread, outThread;
    private volatile boolean running = false;

    // 출력 쪽 상태
    private volatile long framesWritten = 0;
    private volatile long outTsFrame = -1, outTsNano = 0;
    private volatile long beepStart = -1;
    private volatile float beepVol = 0.9f;
    private final int beepLen, ramp;

    // 입력 쪽 상태
    volatile boolean inHw = false, rawSource = false;

    // 장치 선택: mic = auto(USB 있으면 USB) | builtin, out = speaker(태블릿 스피커 고정) | auto
    private final AudioManager am;
    private volatile String micPref = "auto", outPref = "speaker";
    private volatile boolean routePosted = false, routeChanged = false;

    Engine(Context c, Listener l) {
        ctx = c;
        listener = l;
        am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        int rate = 48000, fpb = 192;
        try { rate = Integer.parseInt(am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)); } catch (Exception ignored) { }
        try { fpb = Integer.parseInt(am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)); } catch (Exception ignored) { }
        if (rate < 8000) rate = 48000;
        if (fpb < 64 || fpb > 2048) fpb = 192;
        sr = rate;
        blk = fpb;
        beepLen = (int) (0.08 * sr);
        ramp = Math.max(1, (int) (0.002 * sr));
        rawSource = "true".equals(am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED));
        det = new Detector(sr, json -> listener.onEvent(json));
        // USB 마이크를 꽂거나 뽑으면 장치를 다시 고름
        am.registerAudioDeviceCallback(new AudioDeviceCallback() {
            @Override public void onAudioDevicesAdded(AudioDeviceInfo[] d) { if (hasUsb(d)) reroute(); }
            @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] d) { if (hasUsb(d)) reroute(); }
        }, new Handler(Looper.getMainLooper()));
    }

    private static boolean isUsb(int t) {
        return t == AudioDeviceInfo.TYPE_USB_DEVICE || t == AudioDeviceInfo.TYPE_USB_HEADSET || t == AudioDeviceInfo.TYPE_USB_ACCESSORY;
    }

    private static boolean hasUsb(AudioDeviceInfo[] ds) {
        for (AudioDeviceInfo d : ds) if (isUsb(d.getType())) return true;
        return false;
    }

    private AudioDeviceInfo find(int flag, boolean usb, int type) {
        for (AudioDeviceInfo d : am.getDevices(flag)) {
            if (usb ? isUsb(d.getType()) : d.getType() == type) return d;
        }
        return null;
    }

    void setRoute(String mic, String out) {
        micPref = "builtin".equals(mic) ? "builtin" : "auto";
        outPref = "auto".equals(out) ? "auto" : "speaker";
        reroute();
    }

    private void reroute() {
        new Thread(() -> {
            synchronized (Engine.this) {
                if (running) { routeChanged = true; stop(); start(); }
                else postRoute(false);
            }
        }, "kendo-route").start();
    }

    private static String kind(AudioDeviceInfo d) {
        if (d == null) return "none";
        int t = d.getType();
        if (isUsb(t)) return "usb";
        if (t == AudioDeviceInfo.TYPE_BUILTIN_MIC || t == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || t == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) return "builtin";
        if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return "bluetooth";
        if (t == AudioDeviceInfo.TYPE_WIRED_HEADSET || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES) return "wired";
        return "other";
    }

    /** 지금 실제로 쓰는 마이크·스피커를 화면에 알림 */
    void postRoute(boolean changed) {
        try {
            AudioDeviceInfo in = null, out = null;
            AudioRecord r = rec; AudioTrack t = trk;
            if (r != null) in = r.getRoutedDevice();
            if (t != null) out = t.getRoutedDevice();
            JSONObject o = new JSONObject();
            o.put("type", "route");
            o.put("mic", in != null ? String.valueOf(in.getProductName()) : "");
            o.put("micType", kind(in));
            o.put("out", out != null ? String.valueOf(out.getProductName()) : "");
            o.put("outType", kind(out));
            o.put("usb", find(AudioManager.GET_DEVICES_INPUTS, true, 0) != null);
            o.put("running", running);
            o.put("changed", changed);
            listener.onEvent(o.toString());
        } catch (Throwable ignored) { }
    }

    static double now() { return System.nanoTime() / 1e9; }

    boolean hasPermission() {
        return ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    synchronized boolean start() {
        if (running) return true;
        if (!hasPermission()) return false;
        try {
            openOutput();
            openInput();
        } catch (Throwable e) {
            closeAll();
            return false;
        }
        running = true;
        routePosted = false;
        outThread = new Thread(this::outLoop, "kendo-out");
        inThread = new Thread(this::inLoop, "kendo-in");
        outThread.start();
        inThread.start();
        return true;
    }

    synchronized void stop() {
        if (!running) return;
        running = false;
        try { if (inThread != null) inThread.join(500); } catch (InterruptedException ignored) { }
        try { if (outThread != null) outThread.join(500); } catch (InterruptedException ignored) { }
        closeAll();
    }

    boolean isRunning() { return running; }

    private void closeAll() {
        try { if (rec != null) { rec.stop(); rec.release(); } } catch (Throwable ignored) { }
        try { if (trk != null) { trk.stop(); trk.release(); } } catch (Throwable ignored) { }
        rec = null; trk = null;
        outTsFrame = -1; framesWritten = 0; beepStart = -1; inHw = false;
    }

    private void openOutput() {
        int min = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT);
        AudioTrack.Builder b = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(sr)
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(Math.max(min, blk * 4 * 4))
                .setTransferMode(AudioTrack.MODE_STREAM);
        if (Build.VERSION.SDK_INT >= 26) b.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
        trk = b.build();
        if ("speaker".equals(outPref)) {
            AudioDeviceInfo spk = find(AudioManager.GET_DEVICES_OUTPUTS, false, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER);
            if (spk != null) trk.setPreferredDevice(spk);
        }
        try { trk.setBufferSizeInFrames(blk * 2); } catch (Throwable ignored) { }
        trk.play();
    }

    private void openInput() {
        int src = rawSource ? MediaRecorder.AudioSource.UNPROCESSED : MediaRecorder.AudioSource.VOICE_RECOGNITION;
        int min = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT);
        rec = new AudioRecord.Builder()
                .setAudioSource(src)
                .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(sr)
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .setBufferSizeInBytes(Math.max(min, blk * 4 * 8))
                .build();
        AudioDeviceInfo mic = "builtin".equals(micPref)
                ? find(AudioManager.GET_DEVICES_INPUTS, false, AudioDeviceInfo.TYPE_BUILTIN_MIC)
                : find(AudioManager.GET_DEVICES_INPUTS, true, 0);
        if (mic != null) rec.setPreferredDevice(mic);
        int sid = rec.getAudioSessionId();
        // 기기가 붙이는 에코 제거·잡음 제거·자동 음량을 가능한 한 끔
        try { if (AcousticEchoCanceler.isAvailable()) { AcousticEchoCanceler e = AcousticEchoCanceler.create(sid); if (e != null) e.setEnabled(false); } } catch (Throwable ignored) { }
        try { if (NoiseSuppressor.isAvailable()) { NoiseSuppressor e = NoiseSuppressor.create(sid); if (e != null) e.setEnabled(false); } } catch (Throwable ignored) { }
        try { if (AutomaticGainControl.isAvailable()) { AutomaticGainControl e = AutomaticGainControl.create(sid); if (e != null) e.setEnabled(false); } } catch (Throwable ignored) { }
        rec.startRecording();
    }

    // ---------- 스피커 ----------
    private void outLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        float[] buf = new float[blk];
        AudioTimestamp ts = new AudioTimestamp();
        long lastTs = 0;
        double w = 2 * Math.PI * 2000.0 / sr;
        while (running) {
            AudioTrack t = trk;
            if (t == null) break;
            long f0 = framesWritten;
            long bs = beepStart;
            float vol = beepVol;
            for (int i = 0; i < blk; i++) {
                float s = 0f;
                if (bs >= 0) {
                    long k = f0 + i - bs;
                    if (k >= 0 && k < beepLen) {
                        double env = Math.min(1.0, Math.min(k / (double) ramp, (beepLen - k) / (double) ramp));
                        s = (float) (vol * env * Math.sin(w * k));
                    }
                }
                buf[i] = s;
            }
            if (bs >= 0 && f0 + blk >= bs + beepLen && beepStart == bs) beepStart = -1;
            int n = t.write(buf, 0, blk, AudioTrack.WRITE_BLOCKING);
            if (n > 0) framesWritten = f0 + n;
            long nowN = System.nanoTime();
            if (nowN - lastTs > 250_000_000L) {
                lastTs = nowN;
                try {
                    if (t.getTimestamp(ts) && ts.framePosition > 0) { outTsFrame = ts.framePosition; outTsNano = ts.nanoTime; }
                } catch (Throwable ignored) { }
            }
        }
    }

    /** 시각(초)에 스피커에서 실제로 소리가 나도록 삐 소리를 예약. 실제 예정 시각(초)을 돌려줌. */
    double beep(double atSec, double vol) {
        beepVol = (float) Math.max(0, Math.min(1, vol));
        long atNs = (long) (atSec * 1e9);
        long f;
        long tf = outTsFrame;
        if (tf > 0) {
            f = tf + Math.round((atNs - outTsNano) * (double) sr / 1e9);
        } else {
            // 하드웨어 시각을 아직 못 받았으면: 지금 쓰고 있는 위치에서 버퍼만큼 늦게 나온다고 봄
            AudioTrack t = trk;
            long buffered = t != null ? t.getBufferSizeInFrames() : blk * 2L;
            f = framesWritten + Math.round((atNs - System.nanoTime()) * (double) sr / 1e9) - buffered;
        }
        long earliest = framesWritten + blk;
        if (f < earliest) f = earliest;
        beepStart = f;
        return frameToSec(f);
    }

    void cancelBeep() {
        long bs = beepStart;
        if (bs >= 0 && bs > framesWritten) beepStart = -1;
    }

    private double frameToSec(long f) {
        long tf = outTsFrame;
        if (tf > 0) return (outTsNano + (f - tf) * 1e9 / sr) / 1e9;
        AudioTrack t = trk;
        long buffered = t != null ? t.getBufferSizeInFrames() : blk * 2L;
        return (System.nanoTime() + (f - framesWritten + buffered) * 1e9 / sr) / 1e9;
    }

    // ---------- 마이크 ----------
    private void inLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        float[] buf = new float[blk];
        AudioTimestamp ts = new AudioTimestamp();
        long framesRead = 0, tsFrame = -1, tsNano = 0, lastTs = 0;
        while (running) {
            AudioRecord r = rec;
            if (r == null) break;
            int n = r.read(buf, 0, blk, AudioRecord.READ_BLOCKING);
            if (n <= 0) continue;
            long nowN = System.nanoTime();
            if (nowN - lastTs > 250_000_000L) {
                lastTs = nowN;
                try {
                    if (r.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS && ts.framePosition > 0) {
                        tsFrame = ts.framePosition; tsNano = ts.nanoTime; inHw = true;
                    }
                } catch (Throwable ignored) { }
            }
            double t0;
            if (tsFrame > 0) t0 = (tsNano + (framesRead - tsFrame) * 1e9 / sr) / 1e9;
            else t0 = (nowN - n * 1e9 / sr) / 1e9; // 하드웨어 시각이 없으면 읽은 순간 기준(약간 늦게 잡힘)
            det.process(buf, n, t0);
            framesRead += n;
            if (!routePosted && framesRead > sr / 5) { routePosted = true; boolean ch = routeChanged; routeChanged = false; postRoute(ch); }
        }
    }

    String info() {
        return "{\"sr\":" + sr + ",\"blk\":" + blk + ",\"raw\":" + rawSource + ",\"inHw\":" + inHw + ",\"outHw\":" + (outTsFrame > 0) + "}";
    }
}
