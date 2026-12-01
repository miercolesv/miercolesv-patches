package p;

import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;
import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Typeface;
import android.os.Build;
import android.util.Log;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;
import java.nio.FloatBuffer;
import java.util.Collections;
import java.util.Locale;
import java.util.Random;

/**
 * Stem separation benchmark (temporary): Settings > Playback > "Stem separation test".
 *
 * Times every .onnx model in Android/data/com.spotify.music/files/pitchmod/ with several
 * ONNX Runtime setups and reports the real-time factor (processing time / audio time).
 * Below ~0.6 a model can separate live while the song plays; above 1.0 it cannot.
 * Results go to the dialog and to logcat (tag PitchMod). Input is noise: speed only.
 */
public final class StemBench implements gf50, yf50, Runnable {
    private static final String TAG = "PitchMod";
    private static volatile boolean running;

    private Activity act;
    private TextView out;
    private final StringBuilder log = new StringBuilder();

    // ---- Settings row ------------------------------------------------------------------

    /** Settings action row: no URI to open. */
    public Object invoke(Object o) {
        return null;
    }

    /** Settings action row click. */
    public Object J(Object a, Object b, Object c, Object d) {
        Activity activity = PitchModRate.activity();
        if (activity == null || running) return ntk1.a;
        act = activity;
        activity.runOnUiThread(new Runnable() {
            public void run() { showDialog(); }
        });
        running = true;
        Thread t = new Thread(this, "pitchmod-stem-bench");
        t.setPriority(Thread.MAX_PRIORITY);
        t.start();
        return ntk1.a;
    }

    private void showDialog() {
        out = new TextView(act);
        out.setTypeface(Typeface.MONOSPACE);
        out.setTextSize(12);
        out.setTextIsSelectable(true);
        int pad = Math.round(16 * act.getResources().getDisplayMetrics().density);
        out.setPadding(pad, pad, pad, pad);
        out.setText(log);
        ScrollView scroll = new ScrollView(act);
        scroll.addView(out);
        new AlertDialog.Builder(act, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                .setTitle("Stem separation test")
                .setView(scroll)
                .setPositiveButton("Close", null)
                .show();
    }

    private void say(String line) {
        Log.i(TAG, "bench: " + line);
        synchronized (log) { log.append(line).append('\n'); }
        final String text;
        synchronized (log) { text = log.toString(); }
        if (act != null) act.runOnUiThread(new Runnable() {
            public void run() { if (out != null) out.setText(text); }
        });
    }

    // ---- benchmark ----------------------------------------------------------------------

    public void run() {
        try {
            bench();
        } catch (Throwable t) {
            say("failed: " + t);
            Log.w(TAG, "bench failed", t);
        } finally {
            running = false;
        }
    }

    private void bench() throws Exception {
        String soc = "";
        try { soc = (String) Build.class.getField("SOC_MODEL").get(null); } catch (Throwable ignored) { }
        say(Build.MANUFACTURER + " " + Build.MODEL + (soc.length() > 0 ? " (" + soc + ")" : "")
                + ", " + Runtime.getRuntime().availableProcessors() + " cores, Android " + Build.VERSION.RELEASE);
        File dir = act.getExternalFilesDir("pitchmod");
        File[] models = dir == null ? null : dir.listFiles();
        int count = 0;
        if (models != null) for (File f : models) if (f.getName().endsWith(".onnx")) count++;
        if (count == 0) {
            say("No .onnx model found. Copy one to:\n" + (dir == null ? "(storage unavailable)" : dir.getAbsolutePath())
                    + "\n\nadb push htdemucs_fp16weights.onnx " + (dir == null ? "" : dir.getAbsolutePath()));
            return;
        }
        say("Running, this takes a few minutes. Keep Spotify open.\n");
        OrtEnvironment env = OrtEnvironment.getEnvironment();
        int cores = Runtime.getRuntime().availableProcessors();
        for (File model : models) {
            if (!model.getName().endsWith(".onnx")) continue;
            say("== " + model.getName() + String.format(Locale.US, " (%.0f MB)", model.length() / 1e6));
            setup(env, model, "CPU, 4 threads", 4, 0);
            if (cores > 4) setup(env, model, "CPU, " + cores + " threads", cores, 0);
            setup(env, model, "XNNPACK, 4 threads", 1, 1);
            setup(env, model, "NNAPI (GPU/NPU)", 4, 2);
        }
        say("\nRTF = processing time / audio time. Live needs RTF below ~0.6.");
    }

    /** kind: 0 CPU, 1 XNNPACK, 2 NNAPI. */
    private void setup(OrtEnvironment env, File model, String name, int threads, int kind) {
        OrtSession session = null;
        OnnxTensor input = null;
        try {
            OrtSession.SessionOptions o = new OrtSession.SessionOptions();
            o.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            o.setIntraOpNumThreads(threads);
            if (kind == 1) o.addXnnpack(Collections.singletonMap("intra_op_num_threads", "4"));
            if (kind == 2) o.addNnapi();
            long t0 = System.nanoTime();
            session = env.createSession(model.getAbsolutePath(), o);
            double load = (System.nanoTime() - t0) / 1e9;

            String inName = session.getInputNames().iterator().next();
            NodeInfo info = session.getInputInfo().get(inName);
            long[] shape = ((TensorInfo) info.getInfo()).getShape().clone();
            for (int i = 0; i < shape.length; i++) if (shape[i] < 0) shape[i] = i == shape.length - 1 ? 343980 : 1;
            long n = 1;
            for (long d : shape) n *= d;
            float[] data = new float[(int) n];
            Random r = new Random(1);
            for (int i = 0; i < data.length; i++) data[i] = (float) (r.nextGaussian() * 0.1);
            input = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape);
            double audio = audioSeconds(shape);

            run(session, inName, input);                       // warm-up
            t0 = System.nanoTime();
            run(session, inName, input);
            double sec = (System.nanoTime() - t0) / 1e9;
            if (sec < 20) {                                    // second timed run if cheap enough
                t0 = System.nanoTime();
                run(session, inName, input);
                sec = (sec + (System.nanoTime() - t0) / 1e9) / 2;
            }
            if (audio > 0) {
                double rtf = sec / audio;
                say(String.format(Locale.US, "%-20s load %4.1fs  %.1fs audio in %.2fs  RTF %.2f  %s",
                        name, load, audio, sec, rtf, rtf < 0.6 ? "live: yes" : rtf < 0.9 ? "live: tight" : "live: no"));
            } else {
                say(String.format(Locale.US, "%-20s load %4.1fs  run %.2fs (input %s)", name, load, sec,
                        java.util.Arrays.toString(shape)));
            }
        } catch (Throwable t) {
            say(String.format(Locale.US, "%-20s failed: %s", name, t.getMessage() == null ? t.toString() : t.getMessage()));
            Log.w(TAG, "bench " + name, t);
        } finally {
            if (input != null) input.close();
            if (session != null) try { session.close(); } catch (Throwable ignored) { }
            System.gc();
        }
    }

    private static void run(OrtSession s, String name, OnnxTensor in) throws Exception {
        OrtSession.Result res = s.run(Collections.singletonMap(name, in));
        res.close();
    }

    /**
     * Audio covered by one run: waveform models (1, 2, samples) at 44.1 kHz, MDX-Net style
     * spectrogram models (1, 4, bins, frames) at hop 1024; 0 if unknown.
     */
    private static double audioSeconds(long[] shape) {
        if (shape.length == 3 && shape[1] == 2) return shape[2] / 44100.0;
        if (shape.length == 4 && shape[1] == 4) return shape[3] * 1024 / 44100.0;
        return 0;
    }
}
