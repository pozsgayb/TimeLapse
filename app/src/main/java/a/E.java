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

public class E extends BaseActivity implements SurfaceHolder.Callback, CameraEx.ShutterListener {

    private static class Step {
        final int n, d, iso;
        final boolean seek;
        final long expMs;
        final int cfgCount, cfgPeriod;
        Step(int n, int d, int iso, boolean seek, long expMs, int cfgCount, int cfgPeriod) {
            this.n = n; this.d = d; this.iso = iso; this.seek = seek;
            this.expMs = expMs; this.cfgCount = cfgCount; this.cfgPeriod = cfgPeriod;
        }
    }

    private static final String[] TEST_NAMES = {
            "1: Bracket 3 shots (3.0EV), base 1/250",
            "2: Bracket 5 shots (3.0EV), base 1/60",
            "3: Ramp 10 shots up and down",
            "4: Bracket 5 shots (1.0EV), base 1/60",
            "5: COMBO 3x5 shots (1.0EV), 2 cycles",
            "6: Bracket 9 shots (1.0EV), base 1/60",
            "7: COMBO 9+5 shots (1.0EV), 2 cycles",
            "8: 3x5 shots (3.0EV) bases 1/60,1/30,1/15 x2"
    };
    private static final int CYCLES = 2;

    private final Handler handler = new Handler();
    private final List<String> allLines = new ArrayList<String>();
    private final List<Long> bStarts = new ArrayList<Long>();
    private final long appStart = SystemClock.elapsedRealtime();

    private TextView tv;
    private SurfaceView surfaceView;
    private SurfaceHolder holder;
    private CameraEx cameraEx;
    private CameraEx.AutoPictureReviewControl autoReviewControl;

    private boolean probed = false;
    private boolean running = false;
    private boolean waiting = false;
    private boolean silent = false;
    private boolean enterArmed = false;
    private long resumeTime = 0;
    private int savedCount = 0;

    private int selected = 7;
    private long waitMs = 0;

    private Step[] plan;
    private long[] cbMs, gapMs, setMs;
    private int idx = -1;
    private long runStart, triggerTime, lastTriggerTime;

    private int sign = -1;
    private int strategy = 0;
    private int stall = 0;
    private int lastCount = -1;
    private int lastPeriod = -1;
    private double knownLog2 = Double.NaN;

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

        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            public void uncaughtException(Thread t, Throwable e) {
                try {
                    writeUnsaved();
                    File dir = new File(Environment.getExternalStorageDirectory(), "ECLIPSE");
                    dir.mkdirs();
                    FileWriter w = new FileWriter(new File(dir, "CRASH.TXT"), true);
                    w.write("==== crash ====\n");
                    java.io.PrintWriter pw = new java.io.PrintWriter(w);
                    e.printStackTrace(pw);
                    pw.flush();
                    w.close();
                } catch (Throwable x) { }
                android.os.Process.killProcess(android.os.Process.myPid());
                System.exit(10);
            }
        });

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

        configureDrive(0, 0);
        setAutoPowerOffMode(false);

        if (!probed) {
            probed = true;
            log("BUILD 0.13 tracked");
            double s = readShutter();
            log("now: SS=" + (Double.isNaN(s) ? "?" : fmt(s)) + " (raw " + rawPair() + ")");
            probeBracket();
            showSelection();
            log("LEFT/RIGHT test, UP/DOWN wait, FN silent, ENTER run, MENU exit");
            writeUnsaved();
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
    protected boolean onFnKeyDown() { return true; }

    @Override
    protected boolean onFnKeyUp() {
        if (!running) {
            silent = !silent;
            configureDrive(0, 0);
            showSelection();
        }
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
        log("TEST " + TEST_NAMES[selected] + " | wait " + waitMs + "ms | silent "
                + (silent ? "ON" : "OFF"));
    }

    // ---------- plans ----------

    private static long ms(int n, int d) {
        return Math.round(1000.0 * n / d);
    }

    private static void addBracket(List<Step> out, int count, int period, int baseN, int baseD,
                                   int[] eN, int[] eD) {
        for (int i = 0; i < count; i++) {
            out.add(new Step(baseN, baseD, 100, i == 0, ms(eN[i], eD[i]),
                    i == 0 ? count : -1, i == 0 ? period : 0));
        }
    }

    private Step[] buildPlan(int test) {
        List<Step> p = new ArrayList<Step>();
        if (test == 0) {
            addBracket(p, 3, 30, 1, 250, new int[]{1, 1, 1}, new int[]{2000, 250, 30});
        } else if (test == 1) {
            addBracket(p, 5, 30, 1, 60, new int[]{1, 1, 1, 1, 1}, new int[]{4000, 500, 60, 8, 1});
        } else if (test == 2) {
            int[] n = {1, 1, 1, 1, 1, 4, 1, 1, 1, 1};
            int[] d = {4000, 500, 60, 8, 1, 1, 1, 8, 60, 500};
            for (int i = 0; i < n.length; i++) {
                p.add(new Step(n[i], d[i], 100, true, ms(n[i], d[i]), i == 0 ? 0 : -1, 0));
            }
        } else if (test == 3) {
            addBracket(p, 5, 10, 1, 60,
                    new int[]{1, 1, 1, 1, 1},
                    new int[]{250, 125, 60, 30, 15});
        } else if (test == 4) {
            for (int c = 0; c < CYCLES; c++) {
                addBracket(p, 5, 10, 1, 1000,
                        new int[]{1, 1, 1, 1, 1},
                        new int[]{4000, 2000, 1000, 500, 250});
                addBracket(p, 5, 10, 1, 30,
                        new int[]{1, 1, 1, 1, 1},
                        new int[]{125, 60, 30, 15, 8});
                addBracket(p, 5, 10, 1, 1,
                        new int[]{1, 1, 1, 2, 4},
                        new int[]{4, 2, 1, 1, 1});
            }
        } else if (test == 5) {
            addBracket(p, 9, 10, 1, 60,
                    new int[]{1, 1, 1, 1, 1, 1, 1, 1, 1},
                    new int[]{1000, 500, 250, 125, 60, 30, 15, 8, 4});
        } else if (test == 6) {
            for (int c = 0; c < CYCLES; c++) {
                addBracket(p, 9, 10, 1, 250,
                        new int[]{1, 1, 1, 1, 1, 1, 1, 1, 1},
                        new int[]{4000, 2000, 1000, 500, 250, 125, 60, 30, 15});
                addBracket(p, 5, 10, 1, 2,
                        new int[]{1, 1, 1, 1, 2},
                        new int[]{8, 4, 2, 1, 1});
            }
        } else {
            for (int c = 0; c < CYCLES; c++) {
                addBracket(p, 5, 30, 1, 60,
                        new int[]{1, 1, 1, 1, 1},
                        new int[]{4000, 500, 60, 8, 1});
                addBracket(p, 5, 30, 1, 30,
                        new int[]{1, 1, 1, 1, 2},
                        new int[]{2000, 250, 30, 4, 1});
                addBracket(p, 5, 30, 1, 15,
                        new int[]{1, 1, 1, 1, 4},
                        new int[]{1000, 125, 15, 2, 1});
            }
        }
        return p.toArray(new Step[p.size()]);
    }

    private static boolean listHas(String list, int v) {
        if (list == null) return false;
        String[] parts = list.split("[^0-9]+");
        for (String s : parts) {
            if (s.length() == 0) continue;
            try {
                if (Integer.parseInt(s) == v) return true;
            } catch (NumberFormatException e) { }
        }
        return false;
    }

    private void probeBracket() {
        try {
            Camera.Parameters p0 = cameraEx.getNormalCamera().getParameters();
            CameraEx.ParametersModifier m0 = cameraEx.createParametersModifier(p0);
            log("menu state: num=" + call(m0, "getNumOfBracketPicture")
                    + " step=" + call(m0, "getExposureBracketPeriod")
                    + " mode=" + call(m0, "getExposureBracketMode")
                    + " order=" + call(m0, "getBracketOrder"));
            writeUnsaved();
        } catch (Throwable t) {
            log("menu state error: " + t);
        }
        String[] modes = {"single", "continue"};
        int[] periods = {3, 5, 7, 10, 20, 30};
        for (int a = 0; a < modes.length; a++) {
            for (int b = 0; b < periods.length; b++) {
                try {
                    Camera cam = cameraEx.getNormalCamera();
                    Camera.Parameters params = cam.getParameters();
                    CameraEx.ParametersModifier m = cameraEx.createParametersModifier(params);
                    m.setDriveMode(CameraEx.ParametersModifier.DRIVE_MODE_BRACKET);
                    m.setBracketMode(CameraEx.ParametersModifier.BRACKET_MODE_EXPOSURE);
                    m.setExposureBracketMode(modes[a]);
                    m.setExposureBracketPeriod(periods[b]);
                    cam.setParameters(params);
                    Camera.Parameters p2 = cam.getParameters();
                    CameraEx.ParametersModifier m2 = cameraEx.createParametersModifier(p2);
                    log(modes[a] + " step " + periods[b] + ": counts="
                            + call(m2, "getSupportedNumsOfBracketPicture")
                            + " (now " + call(m2, "getNumOfBracketPicture") + ")");
                    writeUnsaved();
                } catch (Throwable t) {
                    log(modes[a] + " step " + periods[b] + " error: " + t);
                }
            }
        }
        configureDrive(0, 0);
    }

    private boolean configureDrive(int count, int period) {
        boolean ok = true;
        try {
            Camera cam = cameraEx.getNormalCamera();
            Camera.Parameters params = cam.getParameters();
            CameraEx.ParametersModifier m = cameraEx.createParametersModifier(params);
            if (count > 0) {
                // step 1: bracket mode and step size first
                m.setDriveMode(CameraEx.ParametersModifier.DRIVE_MODE_BRACKET);
                m.setBracketMode(CameraEx.ParametersModifier.BRACKET_MODE_EXPOSURE);
                m.setExposureBracketMode(CameraEx.ParametersModifier.EXPOSURE_BRACKET_MODE_SINGLE);
                m.setExposureBracketPeriod(period);
                cam.setParameters(params);

                // step 2: now the number of shots
                params = cam.getParameters();
                m = cameraEx.createParametersModifier(params);
                String sn = call(m, "getSupportedNumsOfBracketPicture");
                log("   supported counts at step " + period + ": " + sn);
                if (!listHas(sn, count)) {
                    log("!! " + count + " not offered here (" + sn + ") -> not trying");
                    return false;
                }
                writeUnsaved();
                m.setNumOfBracketPicture(count);
                try {
                    for (Method me : m.getClass().getMethods()) {
                        if (me.getName().equals("setBracketOrder") && me.getParameterTypes().length == 1) {
                            me.invoke(m, "start-minus");
                        }
                    }
                } catch (Throwable t) {
                    log("order error: " + t);
                }
                try {
                    m.setSilentShutterMode(silent);
                } catch (Throwable t) {
                    log("silent error: " + t);
                }
                cam.setParameters(params);
            } else {
                m.setDriveMode(CameraEx.ParametersModifier.DRIVE_MODE_SINGLE);
                try {
                    m.setSilentShutterMode(silent);
                } catch (Throwable t) {
                    log("silent error: " + t);
                }
                cam.setParameters(params);
            }

            Camera.Parameters p2 = cam.getParameters();
            CameraEx.ParametersModifier m2 = cameraEx.createParametersModifier(p2);
            String num = call(m2, "getNumOfBracketPicture");
            String per = call(m2, "getExposureBracketPeriod");
            log("   cfg: drive=" + call(m2, "getDriveMode") + " num=" + num + " period=" + per
                    + " order=" + call(m2, "getBracketOrder")
                    + " silent=" + call(m2, "isSilentShutterMode"));
            if (count > 0) {
                ok = String.valueOf(count).equals(num) && String.valueOf(period).equals(per);
            }
        } catch (Throwable t) {
            log("drive config error: " + t);
            ok = false;
        }
        return ok;
    }

    // ---------- run ----------

    private void startSequence() {
        if (running) return;
        running = true;
        plan = buildPlan(selected);
        cbMs = new long[plan.length];
        gapMs = new long[plan.length];
        setMs = new long[plan.length];
        bStarts.clear();
        knownLog2 = Double.NaN;
        lastCount = -1;
        lastPeriod = -1;
        idx = -1;
        runStart = SystemClock.elapsedRealtime();
        log("==== run ====");
        log("--- START " + TEST_NAMES[selected] + " wait " + waitMs + "ms, silent "
                + (silent ? "ON" : "OFF") + ", " + plan.length + " frames ---");
        handler.postDelayed(nextRunnable, 300);
    }

    private void abortRun() {
        running = false;
        waiting = false;
        handler.removeCallbacks(watchdog);
        configureDrive(0, 0);
        log("run aborted");
        handler.post(new Runnable() {
            public void run() { saveLog(); }
        });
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

        if (st.cfgCount > 0) {
            bStarts.add(Long.valueOf(t0 - runStart));
        }
        if (st.cfgCount >= 0) {
            boolean same = st.cfgCount > 0 && st.cfgCount == lastCount
                    && st.cfgPeriod == lastPeriod;
            if (same) {
                log("   bracket config unchanged, skipped");
            } else {
                if (st.cfgCount > 0) {
                    log("   about to configure bracket " + st.cfgCount + " / step " + st.cfgPeriod);
                    writeUnsaved();
                }
                boolean ok = configureDrive(st.cfgCount, st.cfgPeriod);
                log("   config took " + (SystemClock.elapsedRealtime() - t0) + "ms");
                if (!ok) {
                    log("!! camera did not accept bracket " + st.cfgCount + " / step "
                            + st.cfgPeriod + " -> ABORT");
                    abortRun();
                    return;
                }
                lastCount = st.cfgCount;
                lastPeriod = st.cfgPeriod;
            }
        }

        if (st.seek) {
            boolean isoOk = setIsoOnly(st.iso);
            log("#" + (idx + 1) + " base " + label(st) + " ISO" + st.iso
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
            log("#" + (idx + 1) + " fire");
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
        try { cameraEx.cancelTakePicture(); } catch (Throwable t) { log("cancel error: " + t); }
        long extra = Math.max(0L, plan[idx].expMs - dt);
        handler.postDelayed(nextRunnable, waitMs + extra);
    }

    private void finishRun() {
        running = false;
        long total = SystemClock.elapsedRealtime() - runStart;
        log("--- DONE in " + total + "ms ---");
        log("frames: " + plan.length + "  avg fps: "
                + String.format("%.2f", plan.length * 1000.0 / total));
        for (int i = 0; i < bStarts.size(); i++) {
            long a = bStarts.get(i).longValue();
            long b = (i + 1 < bStarts.size()) ? bStarts.get(i + 1).longValue() : total;
            log("bracket " + (i + 1) + ": " + (b - a) + "ms");
        }
        StringBuilder sb = new StringBuilder("set(ms): ");
        for (int i = 0; i < plan.length; i++) sb.append(setMs[i]).append(' ');
        log(sb.toString());
        sb = new StringBuilder("callback(ms): ");
        for (int i = 0; i < plan.length; i++) sb.append(cbMs[i]).append(' ');
        log(sb.toString());
        sb = new StringBuilder("trigger gaps(ms): ");
        for (int i = 0; i < plan.length; i++) sb.append(gapMs[i]).append(' ');
        log(sb.toString());
        configureDrive(0, 0);
        log("ENTER = again, LEFT/RIGHT = other test, MENU = exit");
        handler.post(new Runnable() {
            public void run() { saveLog(); }
        });
    }

    // ---------- shutter speed: step, read back, correct ----------

    private void seekShutter(final int n, final int d, final int attempt,
                             final double prevErr, final Runnable done) {
        if (!running || cameraEx == null) return;
        final double targetLog = log2((double) n / (double) d);
        final boolean tracked = (attempt == 0 && !Double.isNaN(knownLog2));
        double cLog;
        if (tracked) {
            cLog = knownLog2;
        } else {
            double c = readShutter();
            if (Double.isNaN(c)) {
                knownLog2 = Double.NaN;
                log("   cannot read shutter speed");
                done.run();
                return;
            }
            cLog = log2(c);
        }
        final double err = targetLog - cLog;
        if (Math.abs(err) < 0.12) {
            knownLog2 = targetLog;
            log("   shutter already at " + fmt(Math.pow(2.0, targetLog)));
            done.run();
            return;
        }
        if (attempt >= 8) {
            knownLog2 = Double.NaN;
            log("   GAVE UP");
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
        log("   from " + fmt(Math.pow(2.0, cLog)) + (tracked ? " (tracked)" : "")
                + ": need " + need + " thirds, cmd " + cmd);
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
        final long started = SystemClock.elapsedRealtime();
        final long maxWait = 350 + 60L * Math.abs(cmd);
        handler.postDelayed(new Runnable() {
            public void run() {
                if (!running || cameraEx == null) return;
                double c = readShutter();
                boolean hit = !Double.isNaN(c) && Math.abs(log2(c) - targetLog) < 0.12;
                long el = SystemClock.elapsedRealtime() - started;
                if (hit) {
                    knownLog2 = targetLog;
                    log("   settled in " + el + "ms");
                    done.run();
                } else if (el >= maxWait) {
                    seekShutter(n, d, attempt + 1, err, done);
                } else {
                    handler.postDelayed(this, 40);
                }
            }
        }, 60);
    }

    private double log2(double x) {
        return Math.log(x) / Math.log(2.0);
    }

    private String fmt(double v) {
        if (v >= 0.95) return String.format("%.1fs", v);
        return "1/" + Math.round(1.0 / v);
    }

    private String label(Step s) {
        return s.d == 1 ? (s.n + "s") : (s.n + "/" + s.d);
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
            return "SS=" + (Double.isNaN(s) ? "?" : fmt(s)) + " ISO="
                    + call(m, "getISOSensitivity");
        } catch (Throwable t) {
            return "error " + t;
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

    private void log(String s) {
        String line = String.format("%6.2f ", (SystemClock.elapsedRealtime() - appStart) / 1000.0) + s;
        synchronized (allLines) {
            allLines.add(line);
        }
        handler.post(new Runnable() {
            public void run() { refreshText(); }
        });
    }

    private void refreshText() {
        StringBuilder sb = new StringBuilder();
        sb.append("[T").append(selected + 1).append(" | wait ").append(waitMs)
          .append("ms | silent ").append(silent ? "ON" : "OFF").append(" | ")
          .append(running ? "RUNNING" : "idle").append("]\n");
        synchronized (allLines) {
            int start = Math.max(0, allLines.size() - 18);
            for (int i = start; i < allLines.size(); i++) sb.append(allLines.get(i)).append('\n');
        }
        tv.setText(sb.toString());
    }

    private void writeUnsaved() {
        try {
            File dir = new File(Environment.getExternalStorageDirectory(), "ECLIPSE");
            dir.mkdirs();
            FileWriter w = new FileWriter(new File(dir, "LOG.TXT"), true);
            synchronized (allLines) {
                for (int i = savedCount; i < allLines.size(); i++) w.write(allLines.get(i) + "\n");
                savedCount = allLines.size();
            }
            w.close();
        } catch (Throwable t) { }
    }

    private void saveLog() {
        writeUnsaved();
        log("log saved to ECLIPSE/LOG.TXT");
    }
}
