package com.imbd1984.kendotimer;

import java.util.Locale;

/**
 * 마이크 소리에서 삐 소리 도착과 타격음을 찾아내는 감지기.
 * 웹 버전(AudioWorklet)과 같은 규칙을 그대로 옮겼고, 시각은 모두 "실제 녹음된 순간"(초)입니다.
 *
 * mode 0: 쉬는 중
 * mode 1: 신호 전 — 이때 타격음이 나면 부정출발
 * mode 2: 삐 소리가 마이크에 도착하기를 기다리는 중
 * mode 3: 삐 소리(또는 빨간 화면) 이후 타격음을 기다리는 중
 */
final class Detector {
    interface Sink { void post(String json); }

    private final double sr;
    private final Sink sink;

    // 타격 감지 경로: 저음 차단 → 2kHz notch(삐 소리 제거)
    private Biquad hp, nt;
    // 삐 소리 감지 경로: 2kHz 대역만 통과
    private final Biquad bp;

    private int mode = 0;
    private boolean skip = false;
    private double th = 0.25, bth = 0.04, beepAt = 0, ign = 0.15, win = 0.9, fb = 0;
    private int hpl = 1;

    private double bT = 0, be = 0, bs = 0;
    private final double ba;
    private int bc = 0;
    private double pk = 0, bpk = 0;
    private int n = 0;

    Detector(double sampleRate, Sink sink) {
        this.sr = sampleRate;
        this.sink = sink;
        this.ba = 1.0 / (0.0006 * sr);
        this.hp = Biquad.highpass(900, 0.707, sr);
        this.nt = Biquad.notch(2000, 1.0, sr);
        this.bp = Biquad.bandpass(2000, 8.0, sr);
    }

    synchronized void set(String key, double v) {
        switch (key) {
            case "mode": mode = (int) v; if (mode == 1) bc = 0; break;
            case "skip": skip = v != 0; break;
            case "th": th = v; break;
            case "bth": bth = v; break;
            case "beepAt": beepAt = v; break;
            case "ign": ign = v; break;
            case "win": win = v; break;
            case "fb": fb = v; break;
            case "bT": bT = v; break;
            case "hpl": {
                int h = (int) v;
                if (h != hpl) {
                    hpl = h;
                    double f = h == 0 ? 10 : h == 2 ? 2500 : 900;
                    hp = Biquad.highpass(f, 0.707, sr);
                }
                break;
            }
            default: break;
        }
    }

    /** x[0..len) 은 t0(초)에 녹음된 샘플부터 이어지는 소리. */
    synchronized void process(float[] x, int len, double t0) {
        for (int i = 0; i < len; i++) {
            double s = x[i];
            double a = nt.f(hp.f(s));
            double b = bp.f(s);
            double v = Math.abs(a), w = Math.abs(b);
            if (v > pk) pk = v;
            if (w > bpk) bpk = w;
            be += (w * w - be) * ba;
            if (mode == 0) continue;
            double t = t0 + i / sr;

            if (mode == 1) {
                bc = 0;
                if (t < beepAt) {
                    if (v >= th) { mode = 0; post("false", t, Double.NaN, Double.NaN, false); }
                    continue;
                }
                if (skip) { bT = beepAt; mode = 3; } else mode = 2;
            }
            if (mode == 2) {
                if (Math.sqrt(be) >= bth * 0.6) {
                    if (bc == 0) bs = t;
                    bc++;
                    if (bc >= sr * 0.005) { bT = bs; mode = 3; post("beep", bs, Double.NaN, bs - beepAt, false); }
                } else bc = 0;
                if (mode == 2 && t > beepAt + win) { bT = beepAt + fb; mode = 3; post("beep", bT, Double.NaN, Double.NaN, true); }
            } else if (mode == 3) {
                if (t >= bT + ign && v >= th) { mode = 0; post("hit", t, t - bT, Double.NaN, false); }
            }
        }
        n += len;
        if (n >= sr * 0.04) {
            sink.post(String.format(Locale.US, "{\"type\":\"lvl\",\"p\":%.5f,\"b\":%.5f}", pk, bpk));
            pk = 0; bpk = 0; n = 0;
        }
    }

    private void post(String type, double t, double rt, double lat, boolean miss) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"type\":\"").append(type).append("\",\"t\":").append(String.format(Locale.US, "%.6f", t));
        if (!Double.isNaN(rt)) sb.append(",\"rt\":").append(String.format(Locale.US, "%.6f", rt));
        if (!Double.isNaN(lat)) sb.append(",\"lat\":").append(String.format(Locale.US, "%.6f", lat));
        if (miss) sb.append(",\"miss\":true");
        sb.append('}');
        sink.post(sb.toString());
    }

    /** RBJ 쿡북 2차 필터 (웹 오디오 BiquadFilterNode와 같은 방식). */
    static final class Biquad {
        final double b0, b1, b2, a1, a2;
        double x1, x2, y1, y2;

        Biquad(double b0, double b1, double b2, double a0, double a1, double a2) {
            this.b0 = b0 / a0; this.b1 = b1 / a0; this.b2 = b2 / a0; this.a1 = a1 / a0; this.a2 = a2 / a0;
        }

        double f(double x) {
            double y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
            x2 = x1; x1 = x; y2 = y1; y1 = y;
            return y;
        }

        static Biquad highpass(double f, double q, double sr) {
            double w = 2 * Math.PI * f / sr, c = Math.cos(w), al = Math.sin(w) / (2 * q);
            return new Biquad((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al);
        }

        static Biquad notch(double f, double q, double sr) {
            double w = 2 * Math.PI * f / sr, c = Math.cos(w), al = Math.sin(w) / (2 * q);
            return new Biquad(1, -2 * c, 1, 1 + al, -2 * c, 1 - al);
        }

        static Biquad bandpass(double f, double q, double sr) {
            double w = 2 * Math.PI * f / sr, c = Math.cos(w), al = Math.sin(w) / (2 * q);
            return new Biquad(al, 0, -al, 1 + al, -2 * c, 1 - al);
        }
    }
}
