package com.carcams.dualview;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbInterface;
import android.os.Build;
import android.os.Bundle;
import android.os.ConditionVariable;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toast;

import com.herohan.uvcapp.CameraHelper;
import com.herohan.uvcapp.ICameraHelper;
import com.serenegiant.usb.Size;
import com.serenegiant.usb.UVCCamera;
import com.serenegiant.usb.UVCParam;

import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Shows two USB cameras at once: side by side, or one large with the other as a small
 * picture-in-picture window. Remembers which camera is the front and which is the rear.
 */
public class MainActivity extends Activity {

    private static final int FRONT = 0, REAR = 1;
    private static final String[] ROLE_NAME = {"FRONT", "REAR"};
    private static final int LAYOUT_SPLIT = 0, LAYOUT_PIP = 1;

    /** One camera position on screen. */
    private final class Slot {
        final int index;
        int role;
        CameraPane pane;
        ICameraHelper helper;
        volatile UsbDevice device;
        volatile boolean open;
        Slot(int index, int role) { this.index = index; this.role = role; }
    }

    private final Slot[] slots = { new Slot(0, FRONT), new Slot(1, REAR) };
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Object sync = new Object();

    // Android shows one USB permission prompt at a time; queue camera selections.
    private final ConcurrentLinkedQueue<UsbDevice> pending = new ConcurrentLinkedQueue<>();
    private final ConditionVariable pendingChanged = new ConditionVariable();
    private HandlerThread worker;
    private Handler workerHandler;

    private SharedPreferences prefs;
    private FrameLayout root;
    private LinearLayout controls;
    private Button layoutBtn, mirrorBtn, qualityBtn, autoBtn;
    private boolean helpersReady = false;

    private final Runnable hideControls = () -> controls.setVisibility(View.GONE);
    private final Runnable noCameraHint = () -> {
        for (Slot s : slots) {
            if (s.device == null) s.pane.setStatus("No camera connected\nPlug a USB camera in");
        }
    };

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        for (Slot s : slots) {
            s.pane = new CameraPane(this);
            s.pane.setStatus("Looking for camera…");
            final Slot slot = s;
            s.pane.setOnClickListener(v -> onPaneTapped(slot));
            s.pane.texture.setSurfaceTextureListener(textureListener(slot));
            root.addView(s.pane);
        }
        buildControls();
        setContentView(root);

        root.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> {
            if (r - l != or - ol || bt - t != ob - ot) ui.post(this::applyLayout);
        });
        refreshLabels();

        worker = new HandlerThread("camera-select");
        worker.start();
        workerHandler = new Handler(worker.getLooper());
    }

    @Override
    protected void onStart() {
        super.onStart();
        hideSystemBars();
        // Android needs the camera permission before it will hand USB cameras to an app.
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
        } else {
            initHelpers();
        }
        ui.postDelayed(noCameraHint, 4000);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            initHelpers();
        } else {
            for (Slot s : slots) s.pane.setStatus("Camera permission is needed.\nAndroid Settings → Apps → Dual Cameras → Permissions → Camera");
        }
    }

    @Override
    protected void onStop() {
        ui.removeCallbacks(noCameraHint);
        releaseHelpers();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        worker.quitSafely();
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    // ---------------------------------------------------------------- cameras

    private void initHelpers() {
        if (helpersReady) return;
        helpersReady = true;
        for (Slot s : slots) {
            s.helper = new CameraHelper();
            s.helper.setStateCallback(callback(s));
        }
    }

    private void releaseHelpers() {
        if (!helpersReady) return;
        helpersReady = false;
        for (Slot s : slots) {
            if (s.helper != null) { s.helper.release(); s.helper = null; }
            s.device = null;
            s.open = false;
            s.pane.setStatus("Looking for camera…");
        }
        pending.clear();
        pendingChanged.open();
    }

    private void restartCameras() {
        releaseHelpers();
        ui.postDelayed(this::initHelpers, 500);
    }

    /** True for USB video-class devices (not phones, USB sticks, etc.). */
    private static boolean isCamera(UsbDevice d) {
        if (d.getDeviceClass() == 14) return true;
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface intf = d.getInterface(i);
            if (intf.getInterfaceClass() == 14) return true;
        }
        return false;
    }

    /** Something to recognise the same camera next time. */
    private static String keyOf(UsbDevice d) {
        String serial = null;
        try { serial = d.getSerialNumber(); } catch (Exception ignored) { }
        return d.getVendorId() + ":" + d.getProductId() + ":" + (serial == null ? "" : serial);
    }

    /** Decides which window a newly found camera goes to, then opens it there. */
    private void assign(UsbDevice d) {
        if (!isCamera(d)) return;
        Slot target = null;
        synchronized (sync) {
            for (Slot s : slots) if (d.equals(s.device)) return;   // already placed
            String key = keyOf(d);
            String frontKey = prefs.getString("frontKey", null), rearKey = prefs.getString("rearKey", null);
            int wantRole = key.equals(frontKey) ? FRONT : key.equals(rearKey) ? REAR : -1;
            if (wantRole != -1) {
                Slot s = slotWithRole(wantRole);
                if (s.device == null) target = s;
            }
            if (target == null) {
                for (Slot s : slots) if (s.device == null) { target = s; break; }
            }
            if (target == null) return;                              // both windows in use
            target.device = d;
        }
        final Slot slot = target;
        ui.post(() -> slot.pane.setStatus("Connecting…"));
        workerHandler.post(() -> {
            waitTurn(d);
            ICameraHelper h = slot.helper;
            if (h != null) h.selectDevice(d);
        });
    }

    private void waitTurn(UsbDevice d) {
        pending.add(d);
        int waited = 0;
        while (pending.size() > 1 && pending.peek() != d) {
            pendingChanged.block(3000);
            pendingChanged.close();
            // Don't wait forever on a camera that never answered (e.g. unplugged mid-prompt).
            if (++waited >= 10) { UsbDevice stale = pending.poll(); if (stale == d) pending.add(d); waited = 0; }
        }
    }

    private void doneWaiting(UsbDevice d) {
        pending.remove(d);
        pendingChanged.open();
    }

    private ICameraHelper.StateCallback callback(final Slot slot) {
        return new ICameraHelper.StateCallback() {
            @Override public void onAttach(UsbDevice device) {
                // Every helper hears about every device; let only the first one place it.
                if (slot.index == 0) assign(device);
            }

            @Override public void onDeviceOpen(UsbDevice device, boolean isFirstOpen) {
                ICameraHelper h = slot.helper;
                if (h != null && device.equals(slot.device)) {
                    UVCParam param = new UVCParam();
                    // Lets two cameras share one USB connection.
                    param.setQuirks(UVCCamera.UVC_QUIRK_FIX_BANDWIDTH);
                    Size size = pickSize(h, prefs.getBoolean("hd", false));
                    if (size != null) param.setPreviewSize(size);
                    h.openCamera(param);
                }
                doneWaiting(device);
            }

            @Override public void onCameraOpen(UsbDevice device) {
                ICameraHelper h = slot.helper;
                if (h == null || !device.equals(slot.device)) return;
                h.startPreview();
                Size size = h.getPreviewSize();
                slot.open = true;
                ui.post(() -> {
                    if (size != null) slot.pane.setAspect(size.width, size.height);
                    slot.pane.setStatus(null);
                    if (slot.pane.texture.isAvailable() && slot.helper != null) {
                        slot.helper.addSurface(slot.pane.texture.getSurfaceTexture(), false);
                    }
                });
            }

            @Override public void onCameraClose(UsbDevice device) {
                if (!device.equals(slot.device)) return;
                slot.open = false;
                ui.post(() -> {
                    if (slot.helper != null && slot.pane.texture.isAvailable()) {
                        slot.helper.removeSurface(slot.pane.texture.getSurfaceTexture());
                    }
                    slot.pane.setStatus("Camera closed");
                });
            }

            @Override public void onDeviceClose(UsbDevice device) { }

            @Override public void onDetach(UsbDevice device) {
                if (device.equals(slot.device)) {
                    slot.device = null;
                    slot.open = false;
                    ui.post(() -> slot.pane.setStatus("Camera unplugged"));
                }
                doneWaiting(device);
            }

            @Override public void onCancel(UsbDevice device) {
                // The person said no to the USB permission prompt.
                if (device.equals(slot.device)) {
                    slot.device = null;
                    ui.post(() -> slot.pane.setStatus("Permission refused.\nTap here to ask again."));
                }
                doneWaiting(device);
            }
        };
    }

    /** MJPEG keeps the data small enough for two cameras: 640×480, or 1280×720 for HD. */
    private static Size pickSize(ICameraHelper h, boolean hd) {
        List<Size> sizes;
        try { sizes = h.getSupportedSizeList(); } catch (Exception e) { return null; }
        if (sizes == null) return null;
        int wantW = hd ? 1280 : 640, wantH = hd ? 720 : 480;
        Size best = null;
        for (Size s : sizes) {
            if (s.type != UVCCamera.UVC_VS_FRAME_MJPEG) continue;
            if (s.width == wantW && s.height == wantH) return s;
            // Otherwise the largest MJPEG size that isn't bigger than wanted.
            if (s.width <= wantW && s.height <= wantH && (best == null || s.width > best.width)) best = s;
        }
        return best;
    }

    private TextureView.SurfaceTextureListener textureListener(final Slot slot) {
        return new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                if (slot.open && slot.helper != null) slot.helper.addSurface(st, false);
            }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) { }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                if (slot.helper != null) slot.helper.removeSurface(st);
                return true;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) { }
        };
    }

    // ---------------------------------------------------------------- screen layout

    private Slot slotWithRole(int role) { return slots[0].role == role ? slots[0] : slots[1]; }

    private void applyLayout() {
        int w = root.getWidth(), h = root.getHeight();
        if (w == 0 || h == 0) return;
        boolean pip = prefs.getInt("layout", LAYOUT_SPLIT) == LAYOUT_PIP;
        Slot big = slotWithRole(prefs.getInt("bigRole", REAR));
        Slot small = big == slots[0] ? slots[1] : slots[0];

        if (!pip) {
            boolean sideBySide = w >= h;
            for (Slot s : slots) {
                // Front on the left (or top), rear on the right (or bottom).
                int pos = s.role == FRONT ? 0 : 1;
                FrameLayout.LayoutParams lp = sideBySide
                        ? new FrameLayout.LayoutParams(w / 2, h)
                        : new FrameLayout.LayoutParams(w, h / 2);
                if (sideBySide) lp.leftMargin = pos * (w / 2); else lp.topMargin = pos * (h / 2);
                s.pane.setLayoutParams(lp);
                s.pane.setOutlined(false);
            }
        } else {
            big.pane.setLayoutParams(new FrameLayout.LayoutParams(w, h));
            big.pane.setOutlined(false);
            int sw = (int) (w * 0.32f), sh = sw * 9 / 16;
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(sw, sh, Gravity.TOP | Gravity.END);
            lp.setMargins(0, dp(12), dp(12), 0);
            small.pane.setLayoutParams(lp);
            small.pane.setOutlined(true);
            small.pane.bringToFront();
        }
        controls.bringToFront();
        root.requestLayout();
    }

    private void refreshLabels() {
        for (Slot s : slots) {
            s.pane.setLabel(ROLE_NAME[s.role]);
            s.pane.setMirrored(prefs.getBoolean(s.role == REAR ? "mirrorRear" : "mirrorFront", s.role == REAR));
        }
        boolean pip = prefs.getInt("layout", LAYOUT_SPLIT) == LAYOUT_PIP;
        layoutBtn.setText(pip ? "Layout: Big + small" : "Layout: Side by side");
        mirrorBtn.setText(prefs.getBoolean("mirrorRear", true) ? "Mirror rear: On" : "Mirror rear: Off");
        qualityBtn.setText(prefs.getBoolean("hd", false) ? "Quality: HD" : "Quality: Standard");
        autoBtn.setText(autoOpenEnabled() ? "Auto-open: On" : "Auto-open: Off");
        applyLayout();
    }

    private void onPaneTapped(Slot slot) {
        if (slot.device == null && helpersReady) {
            // Retry after a refused permission or a replug.
            ICameraHelper h = slots[0].helper;
            List<UsbDevice> list = h == null ? null : h.getDeviceList();
            if (list != null) for (UsbDevice d : list) assign(d);
        }
        boolean pip = prefs.getInt("layout", LAYOUT_SPLIT) == LAYOUT_PIP;
        int bigRole = prefs.getInt("bigRole", REAR);
        if (pip && slot.role != bigRole) {
            // Tapping the small window makes it the big one.
            prefs.edit().putInt("bigRole", slot.role).apply();
            applyLayout();
        } else {
            showControls();
        }
    }

    // ---------------------------------------------------------------- buttons

    private void buildControls() {
        controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER);
        controls.setBackgroundColor(0xCC000000);
        int p = dp(8);
        controls.setPadding(p, p, p, p);

        layoutBtn = addButton("", v -> {
            boolean pip = prefs.getInt("layout", LAYOUT_SPLIT) == LAYOUT_PIP;
            prefs.edit().putInt("layout", pip ? LAYOUT_SPLIT : LAYOUT_PIP).apply();
            refreshLabels();
        });
        addButton("Swap front/rear", v -> swapRoles());
        mirrorBtn = addButton("", v -> {
            prefs.edit().putBoolean("mirrorRear", !prefs.getBoolean("mirrorRear", true)).apply();
            refreshLabels();
        });
        qualityBtn = addButton("", v -> {
            prefs.edit().putBoolean("hd", !prefs.getBoolean("hd", false)).apply();
            refreshLabels();
            Toast.makeText(this, "Restarting cameras…", Toast.LENGTH_SHORT).show();
            restartCameras();
        });
        autoBtn = addButton("", v -> {
            setAutoOpen(!autoOpenEnabled());
            refreshLabels();
        });
        addButton("Close", v -> finish());

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        root.addView(controls, lp);
        showControls();
    }

    private Button addButton(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        b.setMinHeight(dp(56));
        b.setOnClickListener(v -> { l.onClick(v); showControls(); });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        lp.setMargins(dp(4), 0, dp(4), 0);
        controls.addView(b, lp);
        return b;
    }

    private void showControls() {
        controls.setVisibility(View.VISIBLE);
        controls.bringToFront();
        ui.removeCallbacks(hideControls);
        ui.postDelayed(hideControls, 5000);
    }

    /** Swaps which camera is called FRONT and which REAR, and remembers it. */
    private void swapRoles() {
        int r0 = slots[0].role;
        slots[0].role = slots[1].role;
        slots[1].role = r0;
        SharedPreferences.Editor e = prefs.edit();
        for (Slot s : slots) {
            if (s.device != null) e.putString(s.role == FRONT ? "frontKey" : "rearKey", keyOf(s.device));
        }
        e.apply();
        refreshLabels();
    }

    private boolean autoOpenEnabled() {
        int st = getPackageManager().getComponentEnabledSetting(new ComponentName(this, getPackageName() + ".AutoOpen"));
        return st != PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
    }

    private void setAutoOpen(boolean on) {
        getPackageManager().setComponentEnabledSetting(new ComponentName(this, getPackageName() + ".AutoOpen"),
                on ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP);
    }

    // ---------------------------------------------------------------- helpers

    @SuppressWarnings("deprecation")
    private void hideSystemBars() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
