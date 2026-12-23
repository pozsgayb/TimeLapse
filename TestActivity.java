package com.jonasjuffinger.timelapse;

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

public class TestActivity extends BaseActivity implements SurfaceHolder.Callback, CameraEx.ShutterListener {

    private static final int SHOTS = 5;
    private static final int[] SS_N = {1, 1, 1, 1, 2};
    private static final int[] SS_D = {2000, 500, 60, 1, 1};
    private static final int[] ISO = {100, 100, 100, 100, 200};
    private static final long[] EXP_MS = {1, 2, 17, 1000, 2000};
    private static final long GAP_MS = 300;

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
    private int idx = -1;
    private long runStart, triggerTime, lastTriggerTime;
    private final long[] cbMs = new long[SHOTS];
    private final long[] gapMs = new long[SHOTS];
    private final long[] setMs = new long[SHOTS];

    private final Runnable nextRunnable = new Runnable() {
        public void run() { nextShot(); }
    };

    private final Runnable watchdog = new Runnable() {
        public void run() {
            if (waiting) {
                waiting = false;
                log("!! TIMEOUT: no shutter callback for shot " + (idx + 1));
                try { cameraEx.cancelTakePicture(); } catch (Throwable t) { }
                handler.postDelayed(nextRunnable, GAP_MS);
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
        cameraEx = CameraEx.open(0, null);
        cameraEx.setShutterListener(this);
        holder.addCallback(this);
        autoReviewControl = new CameraEx.AutoPictureReviewControl();
        cameraEx.setAutoPictureReviewControl(autoReviewControl);

        try {
            Camera.Parameters params = cameraEx.getNormalCamera().getParameters();
            CameraEx.ParametersModifier modifier = cameraEx.createParametersModifier(params);
            modifier.setDriveMode(CameraEx.ParametersModifier.DRIVE_MODE_SINGLE);
            cameraEx.getNormalCamera().setParameters(params);
        } catch (Throwable t) {
            log("drive mode error: " + t);
        }

        setAutoPowerOffMode(false);

        if (!probed) {
            probed = true;
            probe();
            log("Ready. ENTER = shoot 5, MENU = exit");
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
    protected boolean onEnterKeyDown() { return true; }

    @Override
    protected boolean onEnterKeyUp() {
        startSequence();
        return true;
    }

    @Override
    protected boolean onMenuKeyDown() { return true; }

    @Override
    protected boolean onMenuKeyUp() {
        onBackPressed();
        return true;
    }

    // ---------- the test sequence ----------

    private void startSequence() {
        if (running) return;
        running = true;
        idx = -1;
        runStart = SystemClock.elapsedRealtime();
        log("--- START ---");
        nextShot();
    }

    private void nextShot() {
        if (!running || cameraEx == null) return;
        idx++;
        if (idx >= SHOTS) {
            finishRun();
            return;
        }
        long t0 = SystemClock.elapsedRealtime();
        try { cameraEx.getNormalCamera().stopPreview(); } catch (Throwable t) { }
        boolean ok = applyExposure(idx);
        long t1 = SystemClock.elapsedRealtime();
        setMs[idx] = t1 - t0;
        log("#" + (idx + 1) + " set " + label(idx) + " ISO" + ISO[idx]
                + (ok ? " ok" : " FAILED") + " (" + setMs[idx] + "ms)");
        log("   readback: " + readBack());

        triggerTime = SystemClock.elapsedRealtime();
        gapMs[idx] = (idx == 0) ? 0 : (triggerTime - lastTriggerTime);
        lastTriggerTime = triggerTime;
        waiting = true;
        try {
            cameraEx.burstableTakePicture();
        } catch (Throwable t) {
            log("trigger error: " + t);
            waiting = false;
            handler.postDelayed(nextRunnable, GAP_MS);
            return;
        }
        handler.postDelayed(watchdog, EXP_MS[idx] + 8000);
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
        long extra = Math.max(0L, EXP_MS[idx] - dt);
        handler.postDelayed(nextRunnable, GAP_MS + extra);
    }

    private void finishRun() {
        running = false;
        long total = SystemClock.elapsedRealtime() - runStart;
        log("--- DONE in " + total + "ms ---");
        StringBuilder sb = new StringBuilder("set(ms): ");
        for (int i = 0; i < SHOTS; i++) sb.append(setMs[i]).append(' ');
        log(sb.toString());
        sb = new StringBuilder("callback(ms): ");
        for (int i = 0; i < SHOTS; i++) sb.append(cbMs[i]).append(' ');
        log(sb.toString());
        sb = new StringBuilder("trigger gaps(ms): ");
        for (int i = 0; i < SHOTS; i++) sb.append(gapMs[i]).append(' ');
        log(sb.toString());
        log("ENTER = again, MENU = exit");
        handler.post(new Runnable() {
            public void run() { saveLog(); }
        });
    }

    // ---------- setting exposure (via reflection, so we learn what exists) ----------

    private String label(int i) {
        return SS_D[i] == 1 ? (SS_N[i] + "s") : ("1/" + SS_D[i]);
    }

    private boolean applyExposure(int i) {
        try {
            Camera cam = cameraEx.getNormalCamera();
            Camera.Parameters params = cam.getParameters();
            CameraEx.ParametersModifier m = cameraEx.createParametersModifier(params);
            boolean s = setShutter(m, SS_N[i], SS_D[i]);
            boolean iso = setIso(m, ISO[i]);
            cam.setParameters(params);
            if (!s) s = setShutter(cameraEx, SS_N[i], SS_D[i]);
            return s && iso;
        } catch (Throwable t) {
            log("apply error: " + t);
            return false;
        }
    }

    private boolean setShutter(Object target, int n, int d) {
        boolean sawOneArg = false;
        for (Method me : target.getClass().getMethods()) {
            if (!me.getName().equals("setShutterSpeed")) continue;
            Class<?>[] p = me.getParameterTypes();
            if (p.length == 2 && p[0] == int.class && p[1] == int.class) {
                try {
                    me.invoke(target, n, d);
                    return true;
                } catch (Throwable t) {
                    log("setShutterSpeed(n,d) error: " + t);
                }
            } else if (p.length == 1) {
                sawOneArg = true;
            }
        }
        if (sawOneArg) log("only 1-arg setShutterSpeed found on " + target.getClass().getSimpleName());
        return false;
    }

    private boolean setIso(Object target, int iso) {
        for (Method me : target.getClass().getMethods()) {
            if (!me.getName().equalsIgnoreCase("setISOSensitivity")) continue;
            Class<?>[] p = me.getParameterTypes();
            if (p.length == 1 && p[0] == int.class) {
                try {
                    me.invoke(target, iso);
                    return true;
                } catch (Throwable t) {
                    log("setISOSensitivity error: " + t);
                }
            }
        }
        return false;
    }

    private String readBack() {
        try {
            Camera.Parameters params = cameraEx.getNormalCamera().getParameters();
            CameraEx.ParametersModifier m = cameraEx.createParametersModifier(params);
            return "SS=" + call(m, "getShutterSpeed") + " ISO=" + call(m, "getISOSensitivity");
        } catch (Throwable t) {
            return "error " + t;
        }
    }

    // ---------- probing what this camera offers ----------

    private void probe() {
        try {
            Camera.Parameters params = cameraEx.getNormalCamera().getParameters();
            CameraEx.ParametersModifier m = cameraEx.createParametersModifier(params);
            log("CameraEx: " + names(cameraEx.getClass()));
            log("Modifier: " + names(m.getClass()));
            log("ISO list: " + call(m, "getSupportedISOSensitivities"));
            log("now: SS=" + call(m, "getShutterSpeed") + " ISO=" + call(m, "getISOSensitivity"));
        } catch (Throwable t) {
            log("probe error: " + t);
        }
    }

    private String names(Class<?> c) {
        TreeSet<String> set = new TreeSet<String>();
        for (Method me : c.getMethods()) {
            String n = me.getName().toLowerCase();
            if (n.contains("shutterspeed") || n.contains("iso") || n.contains("sensitiv")) {
                set.add(me.getName() + "/" + me.getParameterTypes().length);
            }
        }
        return set.toString();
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
        int start = Math.max(0, allLines.size() - 30);
        for (int i = start; i < allLines.size(); i++) sb.append(allLines.get(i)).append('\n');
        tv.setText(sb.toString());
    }

    private void saveLog() {
        try {
            File f = new File(Environment.getExternalStorageDirectory(), "eclipse_test_log.txt");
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
