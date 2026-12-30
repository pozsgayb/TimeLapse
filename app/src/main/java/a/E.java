package a;

import android.graphics.Color;
import android.hardware.Camera;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.SystemClock;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.github.ma1co.pmcademo.app.BaseActivity;
import com.sony.scalar.hardware.CameraEx;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

public class E extends BaseActivity implements SurfaceHolder.Callback, CameraEx.ShutterListener {

    private static class Step {
        final int n, d, iso;
        final boolean seek;
        final long expMs;
        Step(int n, int d, int iso, boolean seek, long expMs) {
            this.n = n; this.d = d; this.iso = iso; this.seek = seek; this.expMs = expMs;
        }
    }

    private static final String[] TEST_NAMES = {
            "1: Bracket 3 shots (3.0EV), base 1/250",
            "2: Bracket 5 shots (3.0EV), base 1/60",
            "3: Ramp 10 shots up and down"
    };
    private static final int BRACKET_PERIOD = 30;

    private final Handler handler = new Handler();
    private final List<String> allLines = new ArrayList<String>();
    private final long appStart = SystemClock.elapsedRealtime();

    private TextView tv;
    private SurfaceView surfaceView;
    private SurfaceHolder holder;
    private CameraEx cameraEx;
    private CameraEx.AutoPictureReviewControl autoReviewControl;

    private boolean probed = false;
    private boolean running = false;
    private boolean waiting = false;

    private int selected = 0;
    private long waitMs = 300;

    private Step[] plan;
    private long[] cbMs, gapMs, setMs;
    private int idx = -1;
    private long runStart, triggerTime, lastTriggerTime;

    private int sign = 1;
    private int strategy = 0;
    private int stall = 0;

    private final Runnable nextRunnable = new Runnable() {
        public void run() { nextShot(); }
    };

    private final Runnable watchdog = new Runnable() {
        public void run() {
            if (waiting) {
                waiting = false;
                log("!! TIMEOUT: no shutter callback for shot " + (idx + 1));
                try { cameraEx.cancelTakePicture(); } catch (Throwable t) { }
                handler.postDelayed(nextRunnable, waitMs);
            }
        }
    };

    // ---------- lifecycle ----------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        FrameLayout root = new FrameLayout(this);
        surfaceView = new SurfaceView(this);
        surfaceView.setZOrderOnTop(false);
        holder = surfaceView.getHolder();
        holder.setType(SurfaceHolder.SURFACE_TYPE_PUSH_BUFFERS);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        tv = new TextView(this);
        tv.setTextColor(Color.WHITE);
        tv.setBackgroundColor(0xBB000000);
        tv.setTextSize(11);
        tv.setPadding(6, 4, 6, 4);
        root.addView(tv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumeTime = SystemClock.elapsedRealtime();
        enterArmed = false;
        cameraEx = CameraEx.open(0, null);
        cameraEx.setShutterListener(this);
        holder.addCallback(this);
        autoReviewControl = new CameraEx.AutoPictureReviewControl();
        cameraEx.setAutoPictureReviewControl(autoReviewControl);

        configureDrive(0);
        setAutoPowerOffMode(false);

        if (!probed) {
            probed = true;
            log("BUILD 0.5 test2");
            probe();
            showSelection();
            log("LEFT/RIGHT = test, UP/DOWN = wait, ENTER = run, MENU = exit");
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        running = false;
        waiting = false;
        handler.removeCallbacksAndMessages(null);
        holder.removeCallback(this);
        autoReviewControl = null;
        if (cameraEx != null) {
            try { cameraEx.getNormalCamera().stopPreview(); } catch (Throwable t) { }
            cameraEx.setAutoPictureReviewControl(null);
            cameraEx.release();
            cameraEx = null;
        }
        setAutoPowerOffMode(true);
    }

    @Override
    public void surfaceCreated(SurfaceHolder h) {
        try {
            cameraEx.getNormalCamera().setPreviewDisplay(h);
        } catch (IOException e) { }
    }

    @Override
    public void surfaceChanged(SurfaceHolder h, int format, int width, int height) { }

    @Override
    public void surfaceDestroyed(SurfaceHolder h) { }

    @Override
    protected void setColorDepth(boolean highQuality) {
        super.setColorDepth(false);
    }

    // ---------- buttons ----------

        private boolean enterArmed = false;
        private long resumeTime = 0;

        @Override
        protected boolean onEnterKeyDown() {
            if (SystemClock.elapsedRealtime() - resumeTime > 1000) enterArmed = true;
            return true;
        }

        @Override
        protected boolean onEnterKeyUp() {
            if (enterArmed) {
                enterArmed = false;
                startSequence();
            }
            return true;
        }

    @Override
    protected boolean onLeftKeyDown() { return true; }

    @Override
    protected boolean onLeftKeyUp() {
        if (!running) { selected = (selected + TEST_NAMES.length - 1) % TEST_NAMES.length; showSelection(); }
        return true;
    }

    @Override
    protected boolean onRightKeyDown() { return true; }

    @Override
    protected boolean onRightKeyUp() {
        if (!running) { selected = (selected + 1) % TEST_NAMES.length; showSelection(); }
        return true;
    }

    @Override
    protected boolean onUpKeyDown() { return true; }

    @Override
    protected boolean onUpKeyUp() {
        if (!running) { waitMs = Math.min(5000, waitMs + 100); showSelection(); }
        return true;
    }

    @Override
    protected boolean onDownKeyDown() { return true; }

    @Override
    protected boolean onDownKeyUp() {
        if (!running) { waitMs = Math.max(0, waitMs - 100); showSelection(); }
        return true;
    }

    @Override
    protected boolean onMenuKeyDown() { return true; }

    @Override
    protected boolean onMenuKeyUp() {
        onBackPressed();
        return true;
    }

    private void showSelection() {
        log("TEST " + TEST_NAMES[selected] + " | wait " + waitMs + "ms");
    }

    // ---------- plans ----------

    private Step[] buildPlan(int test) {
        if (test == 0) {
            return new Step[]{
                    new Step(1, 250, 100, true, 4),
                    new Step(1, 250, 100, false, 0),
                    new Step(1, 250, 100, false, 0)};
        }
        if (test == 1) {
            return new Step[]{
                    new Step(1, 60, 100, true, 17),
                    new Step(1, 60, 100, false, 0),
                    new Step(1, 60, 100, false, 0),
                    new Step(1, 60, 100, false, 0),
                    new Step(1, 60, 100, false, 0)};
        }
        return new Step[]{
                new Step(1, 4000, 100, true, 1),
                new Step(1, 500, 100, true, 2),
                new Step(1, 60, 100, true, 17),
                new Step(1, 8, 100, true, 125),
                new Step(1, 1, 100, true, 1000),
                new Step(4, 1, 100, true, 4000),
                new Step(1, 1, 100, true, 1000),
                new Step(1, 8, 100, true, 125),
                new Step(1, 60, 100, true, 17),
                new Step(1, 500, 100, true, 2)};
    }

    private int bracketCountFor(int test) {
        return test == 0 ? 3 : (test == 1 ? 5 : 0);
    }

    private void configureDrive(int bracketCount) {
        try {
            Camera cam = cameraEx.getNormalCamera();
            Camera.Parameters params = cam.getParameters();
            CameraEx.ParametersModifier m = cameraEx.createParametersModifier(params);
            if (bracketCount > 0) {
                m.setDriveMode(CameraEx.ParametersModifier.DRIVE_MODE_BRACKET);
                m.setBracketMode(CameraEx.ParametersModifier.BRACKET_MODE_EXPOSURE);
                m.setExposureBracketMode(CameraEx.ParametersModifier.EXPOSURE_BRACKET_MODE_SINGLE);
                m.setExposureBracketPeriod(BRACKET_PERIOD);
                m.setNumOfBracketPicture(bracketCount);
            } else {
                m.setDriveMode(CameraEx.ParametersModifier.DRIVE_MODE_SINGLE);
            }
            cam.setParameters(params);
        } catch (Throwable t) {
            log("drive config error: " + t);
        }
    }

    // ---------- run ----------

    private void startSequence() {
        if (running) return;
        running = true;
        plan = buildPlan(selected);
        cbMs = new long[plan.length];
        gapMs = new long[plan.length];
        setMs = new long[plan.length];
        idx = -1;
        runStart = SystemClock.elapsedRealtime();
        log("--- START " + TEST_NAMES[selected] + " wait " + waitMs + "ms ---");
        configureDrive(bracketCountFor(selected));
        handler.postDelayed(nextRunnable, 500);
    }

    private void nextShot() {
        if (!running || cameraEx == null) return;
        idx++;
        if (idx >= plan.length) {
            finishRun();
            return;
        }
        final Step st = plan[idx];
        final long t0 = SystemClock.elapsedRealtime();
        try { cameraEx.getNormalCamera().stopPreview(); } catch (Throwable t) { }
        if (st.seek) {
            boolean isoOk = setIsoOnly(st.iso);
            log("#" + (idx + 1) + " target " + label(st) + " ISO" + st.iso
                    + (isoOk ? " (iso ok)" : " (ISO FAILED)"));
            stall = 0;
            seekShutter(st.n, st.d, 0, Double.NaN, new Runnable() {
                public void run() {
                    setMs[idx] = SystemClock.elapsedRealtime() - t0;
                    log("   ready: " + readBack() + " (" + setMs[idx] + "ms total)");
                    fire();
                }
            });
        } else {
            log("#" + (idx + 1) + " fire (no change) " + readBack());
            setMs[idx] = 0;
            fire();
        }
    }

    private void fire() {
        if (!running || cameraEx == null) return;
        triggerTime = SystemClock.elapsedRealtime();
        gapMs[idx] = (idx == 0) ? 0 : (triggerTime - lastTriggerTime);
        lastTriggerTime = triggerTime;
        waiting = true;
        try {
            cameraEx.burstableTakePicture();
        } catch (Throwable t) {
            log("trigger error: " + t);
            waiting = false;
            handler.postDelayed(nextRunnable, waitMs);
            return;
        }
        handler.postDelayed(watchdog, plan[idx].expMs + 8000);
    }

    @Override
    public void onShutter(int i, CameraEx c) {
        handler.post(new Runnable() {
            public void run() { handleShutter(); }
        });
    }

    private void handleShutter() {
        if (!waiting) {
            log("(extra shutter callback ignored)");
            return;
        }
        waiting = false;
        handler.removeCallbacks(watchdog);
        long dt = SystemClock.elapsedRealtime() - triggerTime;
        cbMs[idx] = dt;
        log("   shutter callback after " + dt + "ms");
        try { cameraEx.cancelTakePicture(); } catch (Throwable t) { log("cancel error: " + t); }
        long extra = Math.max(0L, plan[idx].expMs - dt);
        handler.postDelayed(nextRunnable, waitMs + extra);
    }

    private void finishRun() {
        running = false;
        long total = SystemClock.elapsedRealtime() - runStart;
        log("--- DONE in " + total + "ms ---");
        StringBuilder sb = new StringBuilder("set(ms): ");
        for (int i = 0; i < plan.length; i++) sb.append(setMs[i]).append(' ');
        log(sb.toString());
        sb = new StringBuilder("callback(ms): ");
        for (int i = 0; i < plan.length; i++) sb.append(cbMs[i]).append(' ');
        log(sb.toString());
        sb = new StringBuilder("trigger gaps(ms): ");
        for (int i = 0; i < plan.length; i++) sb.append(gapMs[i]).append(' ');
        log(sb.toString());
        configureDrive(0);
        log("ENTER = again, LEFT/RIGHT = other test, MENU = exit");
        handler.post(new Runnable() {
            public void run() { saveLog(); }
        });
    }

    // ---------- shutter speed: step, read back, correct ----------

    private void seekShutter(final int n, final int d, final int attempt,
                             final double prevErr, final Runnable done) {
        if (!running || cameraEx == null) return;
        final double target = (double) n / (double) d;
        double c = readShutter();
        if (Double.isNaN(c)) {
            log("   cannot read shutter speed");
            done.run();
            return;
        }
        final double err = log2(target / c);
        if (Math.abs(err) < 0.12) {
            log("   shutter reached " + fmt(c));
            done.run();
            return;
        }
        if (attempt >= 8) {
            log("   GAVE UP at " + fmt(c));
            done.run();
            return;
        }
        if (!Double.isNaN(prevErr)) {
            if (Math.abs(err) > Math.abs(prevErr) + 0.1) {
                sign = -sign;
                stall = 0;
                log("   went the wrong way -> flipping direction");
            } else if (Math.abs(err) > Math.abs(prevErr) - 0.05) {
                stall++;
                if (stall >= 2 && strategy == 0) {
                    strategy = 1;
                    stall = 0;
                    log("   adjust did nothing -> using increment/decrement");
                }
            }
        }
        int need = (int) Math.round(err * 3.0);
        if (need == 0) need = (err > 0) ? 1 : -1;
        final int cmd = sign * need;
        log("   now " + fmt(c) + ", need " + need + " thirds, cmd " + cmd
                + (strategy == 0 ? " (adjust)" : " (inc/dec)"));
        try {
            if (strategy == 0) {
                callInt(cameraEx, "adjustShutterSpeed", cmd);
            } else {
                String m = (cmd > 0) ? "incrementShutterSpeed" : "decrementShutterSpeed";
                for (int k = 0; k < Math.abs(cmd); k++) callNoArg(cameraEx, m);
            }
        } catch (Throwable t) {
            log("   step error: " + t);
        }
        long delay = 350 + 60L * Math.abs(cmd);
        handler.postDelayed(new Runnable() {
            public void run() { seekShutter(n, d, attempt + 1, err, done); }
        }, delay);
    }

    private double log2(double x) {
        return Math.log(x) / Math.log(2.0);
    }

    private String fmt(double v) {
        if (v >= 0.95) return String.format("%.1fs", v);
        return "1/" + Math.round(1.0 / v);
    }

    private String label(Step s) {
        return s.d == 1 ? (s.n + "s") : ("1/" + s.d);
    }

    private Object readShutterPair() {
        try {
            Camera.Parameters params = cameraEx.getNormalCamera().getParameters();
            CameraEx.ParametersModifier m = cameraEx.createParametersModifier(params);
            return callObj(m, "getShutterSpeed");
        } catch (Throwable t) {
            return null;
        }
    }

    private double readShutter() {
        try {
            Object o = readShutterPair();
            if (o == null) return Double.NaN;
            Object a = o.getClass().getField("first").get(o);
            Object b = o.getClass().getField("second").get(o);
            double nn = ((Number) a).doubleValue();
            double dd = ((Number) b).doubleValue();
            if (dd == 0) return Double.NaN;
            return nn / dd;
        } catch (Throwable t) {
            return Double.NaN;
        }
    }

    private String rawPair() {
        try {
            Object o = readShutterPair();
            if (o == null) return "null";
            Object a = o.getClass().getField("first").get(o);
            Object b = o.getClass().getField("second").get(o);
            return a + "/" + b;
        } catch (Throwable t) {
            return "?";
        }
    }

    // ---------- ISO ----------

    private boolean setIsoOnly(int iso) {
        try {
            Camera cam = cameraEx.getNormalCamera();
            Camera.Parameters params = cam.getParameters();
            CameraEx.ParametersModifier m = cameraEx.createParametersModifier(params);
            m.setISOSensitivity(iso);
            cam.setParameters(params);
            return true;
        } catch (Throwable t) {
            log("iso error: " + t);
            return false;
        }
    }

    private String readBack() {
        try {
            Camera.Parameters params = cameraEx.getNormalCamera().getParameters();
            CameraEx.ParametersModifier m = cameraEx.createParametersModifier(params);
            double s = readShutter();
            return "SS=" + (Double.isNaN(s) ? "?" : fmt(s)) + " (raw " + rawPair() + ") ISO="
                    + call(m, "getISOSensitivity");
        } catch (Throwable t) {
            return "error " + t;
        }
    }

    // ---------- probing ----------

    private void probe() {
        try {
            Camera.Parameters params = cameraEx.getNormalCamera().getParameters();
            CameraEx.ParametersModifier m = cameraEx.createParametersModifier(params);
            double s = readShutter();
            log("now: SS=" + (Double.isNaN(s) ? "?" : fmt(s)) + " (raw " + rawPair() + ") ISO="
                    + call(m, "getISOSensitivity"));
            TreeSet<String> getters = new TreeSet<String>();
            TreeSet<String> others = new TreeSet<String>();
            for (Method me : m.getClass().getMethods()) {
                String name = me.getName();
                String low = name.toLowerCase();
                if (!(low.contains("bracket") || low.contains("silent") || low.contains("drive"))) continue;
                if (me.getParameterTypes().length == 0 && (name.startsWith("get") || name.startsWith("is"))) {
                    getters.add(name + "=" + call(m, name));
                } else {
                    others.add(name + "/" + me.getParameterTypes().length);
                }
            }
            log("BRACKET/SILENT/DRIVE getters: " + getters);
            log("BRACKET/SILENT/DRIVE other: " + others);
        } catch (Throwable t) {
            log("probe error: " + t);
        }
    }

    // ---------- reflection helpers ----------

    private Object callObj(Object target, String name) throws Exception {
        for (Method me : target.getClass().getMethods()) {
            if (me.getName().equals(name) && me.getParameterTypes().length == 0) {
                return me.invoke(target);
            }
        }
        return null;
    }

    private String call(Object target, String name) {
        try {
            for (Method me : target.getClass().getMethods()) {
                if (me.getName().equals(name) && me.getParameterTypes().length == 0) {
                    return String.valueOf(me.invoke(target));
                }
            }
            return "(no " + name + ")";
        } catch (Throwable t) {
            return "(error " + t + ")";
        }
    }

    private void callInt(Object target, String name, int v) throws Exception {
        for (Method me : target.getClass().getMethods()) {
            Class<?>[] p = me.getParameterTypes();
            if (me.getName().equals(name) && p.length == 1 && p[0] == int.class) {
                me.invoke(target, v);
                return;
            }
        }
        throw new Exception("no method " + name + "(int)");
    }

    private void callNoArg(Object target, String name) throws Exception {
        for (Method me : target.getClass().getMethods()) {
            if (me.getName().equals(name) && me.getParameterTypes().length == 0) {
                me.invoke(target);
                return;
            }
        }
        throw new Exception("no method " + name + "()");
    }

    // ---------- logging ----------

    private void log(final String s) {
        final String line = String.format("%6.2f ", (SystemClock.elapsedRealtime() - appStart) / 1000.0) + s;
        handler.post(new Runnable() {
            public void run() {
                allLines.add(line);
                refreshText();
            }
        });
    }

    private void refreshText() {
        StringBuilder sb = new StringBuilder();
        sb.append("[T").append(selected + 1).append(" | wait ").append(waitMs)
          .append("ms | ").append(running ? "RUNNING" : "idle").append("]\n");
        int start = Math.max(0, allLines.size() - 18);
        for (int i = start; i < allLines.size(); i++) sb.append(allLines.get(i)).append('\n');
        tv.setText(sb.toString());
    }

    private void saveLog() {
        try {
            File dir = new File(Environment.getExternalStorageDirectory(), "ECLIPSE");
            dir.mkdirs();
            File f = new File(dir, "LOG.TXT");
            FileWriter w = new FileWriter(f, true);
            w.write("==== run ====\n");
            for (String l : allLines) w.write(l + "\n");
            w.close();
            log("log saved: " + f.getAbsolutePath());
        } catch (Throwable t) {
            log("log save failed: " + t);
        }
    }
}
