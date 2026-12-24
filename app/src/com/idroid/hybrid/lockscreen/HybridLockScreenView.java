// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.lockscreen;

import android.animation.ValueAnimator;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.animation.DecelerateInterpolator;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import dev.idroid.panel.R;

/**
 * Entire iOS 27-style lock screen drawn on one Canvas: large tabular clock, compact date,
 * iDroid status icons, animated Face ID padlock, grouped notification cards, translucent
 * flashlight/camera buttons, swipe-up gesture and home indicator. No XML layout or external
 * libraries are used.
 */
public final class HybridLockScreenView extends View {
    public interface Host {
        void onUnlockRequested();
        void onCameraRequested();
        void onNotificationSettingsRequested();
        void onNotificationIntent(PendingIntent intent);
    }

    private static final int BUTTON_NONE = 0;
    private static final int BUTTON_TORCH = 1;
    private static final int BUTTON_CAMERA = 2;

    private final Host host;
    private final float density;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LockScreenTorch torch;
    private final Drawable torchIcon;
    private final Drawable cameraIcon;
    private final SimpleDateFormat dateFormat;
    private final SimpleDateFormat timeFormat;
    private final SimpleDateFormat shortTimeFormat;

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint1 = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint2 = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint clockPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint datePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint appPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint bodyPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint timePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint hintPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint lockPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cardPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cardStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint buttonPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint buttonStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint statusPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();
    private final RectF arcRect = new RectF();

    private final List<CardHit> cardHits = new ArrayList<>();
    private final Map<String, Drawable> appIcons = new HashMap<>();
    private List<HybridNotificationListener.Group> groups = Collections.emptyList();
    private String expandedPackage;
    private RectF hintRect;
    private boolean listenerEnabled;

    private float width;
    private float height;
    private float topInset;
    private float bottomInset;
    private float buttonRadius;
    private float buttonCenterY;
    private float torchX;
    private float cameraX;
    private float clockBaseline;
    private float dateBaseline;
    private float lockCenterY;

    private String dateText = "";
    private String timeText = "";
    private int batteryLevel = 100;
    private boolean charging;
    private boolean wifiConnected;
    private boolean torchAvailable;
    private boolean torchOn;

    private float lockProgress;
    private boolean faceScanning;
    private boolean unlocking;
    private ValueAnimator unlockAnimator;
    private ValueAnimator dragAnimator;

    private float downX;
    private float downY;
    private float dragOffset;
    private boolean dragging;
    private int pressedButton = BUTTON_NONE;

    private boolean attached;
    private boolean receiverRegistered;
    private boolean tickerRunning;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!attached) return;
            if (updateClock()) invalidate();
            main.postDelayed(this, 1000L);
        }
    };

    private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            updateBattery(intent);
        }
    };

    private final HybridNotificationListener.Listener notificationListener = () -> {
        if (!attached) return;
        refreshNotifications();
    };

    public HybridLockScreenView(Context context, Host host) {
        super(context);
        this.host = host;
        this.density = getResources().getDisplayMetrics().density;
        setFocusable(true);
        setClickable(true);
        setWillNotDraw(false);

        torchIcon = context.getDrawable(R.drawable.hybrid_ic_flashlight);
        cameraIcon = context.getDrawable(R.drawable.hybrid_ic_camera);
        if (torchIcon != null) torchIcon.mutate();
        if (cameraIcon != null) cameraIcon.mutate();

        Locale locale = Locale.getDefault();
        dateFormat = new SimpleDateFormat("EEEE, MMMM d", locale);
        boolean use24h = android.text.format.DateFormat.is24HourFormat(context);
        timeFormat = new SimpleDateFormat(use24h ? "HH:mm" : "h:mm", locale);
        shortTimeFormat = new SimpleDateFormat("HH:mm", locale);

        int white = context.getColor(R.color.hybrid_lock_text);
        int dim = context.getColor(R.color.hybrid_lock_text_dim);

        clockPaint.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        clockPaint.setColor(white);
        clockPaint.setTextAlign(Paint.Align.CENTER);
        clockPaint.setLetterSpacing(-0.02f);
        clockPaint.setFontFeatureSettings("tnum");
        clockPaint.setSubpixelText(true);

        datePaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        datePaint.setColor(Color.argb(242, 255, 255, 255));
        datePaint.setTextAlign(Paint.Align.CENTER);
        datePaint.setSubpixelText(true);
        datePaint.setTextSize(dp(15f));

        appPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        appPaint.setColor(white);
        appPaint.setTextSize(dp(13.5f));
        appPaint.setSubpixelText(true);

        titlePaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titlePaint.setColor(white);
        titlePaint.setTextSize(dp(13.5f));
        titlePaint.setSubpixelText(true);

        bodyPaint.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        bodyPaint.setColor(dim);
        bodyPaint.setTextSize(dp(13f));
        bodyPaint.setSubpixelText(true);

        timePaint.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        timePaint.setColor(Color.argb(160, 255, 255, 255));
        timePaint.setTextAlign(Paint.Align.RIGHT);
        timePaint.setTextSize(dp(12f));
        timePaint.setSubpixelText(true);

        hintPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        hintPaint.setColor(white);
        hintPaint.setTextAlign(Paint.Align.CENTER);
        hintPaint.setTextSize(dp(14f));
        hintPaint.setSubpixelText(true);

        lockPaint.setColor(white);
        lockPaint.setStrokeCap(Paint.Cap.ROUND);
        lockPaint.setStrokeJoin(Paint.Join.ROUND);

        cardPaint.setColor(context.getColor(R.color.hybrid_lock_card));
        cardStroke.setStyle(Paint.Style.STROKE);
        cardStroke.setStrokeWidth(dp(1f));
        cardStroke.setColor(context.getColor(R.color.hybrid_lock_card_stroke));
        stackPaint.setColor(Color.argb(95, 26, 26, 30));
        barPaint.setColor(Color.argb(220, 255, 255, 255));
        statusPaint.setColor(Color.argb(220, 255, 255, 255));
        statusPaint.setStrokeCap(Paint.Cap.ROUND);
        statusPaint.setStrokeJoin(Paint.Join.ROUND);

        buttonRadius = dp(27f);
        buttonCenterY = dp(76f);
        topInset = dp(26f);
        bottomInset = dp(14f);
        lockCenterY = topInset + dp(18f);

        torch = new LockScreenTorch(context, (available, on) -> {
            torchAvailable = available;
            torchOn = on;
            invalidate();
        });
        torchAvailable = torch.isAvailable();
        torchOn = torch.isOn();
        updateClock();
        listenerEnabled = HybridNotificationListener.isEnabled(context);
        groups = HybridNotificationListener.snapshot();
    }

    private float dp(float value) {
        return value * density;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        if (!receiverRegistered) {
            IntentFilter filter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent sticky;
            if (Build.VERSION.SDK_INT >= 33) {
                sticky = getContext().registerReceiver(batteryReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                sticky = getContext().registerReceiver(batteryReceiver, filter);
            }
            receiverRegistered = true;
            if (sticky != null) updateBattery(sticky);
        }
        HybridNotificationListener.addListener(notificationListener);
        refreshNotifications();
        if (!tickerRunning) {
            tickerRunning = true;
            main.post(tick);
        }
        requestApplyInsets();
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        main.removeCallbacks(tick);
        tickerRunning = false;
        HybridNotificationListener.removeListener(notificationListener);
        if (receiverRegistered) {
            try {
                getContext().unregisterReceiver(batteryReceiver);
            } catch (RuntimeException ignored) {
            }
            receiverRegistered = false;
        }
        if (unlockAnimator != null) {
            unlockAnimator.cancel();
            unlockAnimator = null;
        }
        if (dragAnimator != null) {
            dragAnimator.cancel();
            dragAnimator = null;
        }
        super.onDetachedFromWindow();
    }

    /** Called from the activity's onDestroy; releases the torch callback. */
    public void release() {
        torch.close();
        appIcons.clear();
    }

    @Override
    public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        float newTop = dp(24f);
        float newBottom = dp(14f);
        if (Build.VERSION.SDK_INT >= 30) {
            android.graphics.Insets bars = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            newTop = Math.max(newTop, bars.top);
            newBottom = Math.max(newBottom, bars.bottom);
        } else {
            newTop = Math.max(newTop, insets.getSystemWindowInsetTop());
            newBottom = Math.max(newBottom, insets.getSystemWindowInsetBottom());
        }
        if (newTop != topInset || newBottom != bottomInset) {
            topInset = newTop;
            bottomInset = newBottom;
            lockCenterY = topInset + dp(18f);
            if (height > 0f) {
                buttonCenterY = height - bottomInset - dp(60f);
                cacheButtons();
            }
            invalidate();
        }
        return insets;
    }

    private void cacheButtons() {
        torchX = dp(24f) + buttonRadius;
        cameraX = width - dp(24f) - buttonRadius;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        width = w;
        height = h;
        clockPaint.setTextSize(Math.min(w * 0.238f, dp(108f)));
        datePaint.setTextSize(Math.max(dp(14f), w * 0.039f));
        Paint.FontMetrics cfm = clockPaint.getFontMetrics();
        float clockCenterY = h * 0.212f;
        clockBaseline = clockCenterY - (cfm.ascent + cfm.descent) / 2f;
        dateBaseline = clockBaseline + cfm.ascent - dp(13f);
        float clockBottom = clockBaseline + cfm.descent;
        lockCenterY = topInset + dp(18f);
        buttonCenterY = h - bottomInset - dp(60f);
        cacheButtons();

        int bgTop = getContext().getColor(R.color.hybrid_lock_bg_top);
        int bgBottom = getContext().getColor(R.color.hybrid_lock_bg_bottom);
        bgPaint.setShader(new LinearGradient(0, 0, 0, h, bgTop, bgBottom, Shader.TileMode.CLAMP));
        glowPaint1.setShader(new RadialGradient(w * 0.16f, h * 0.16f, w * 0.95f,
                0x553B5C98, 0x003B5C98, Shader.TileMode.CLAMP));
        glowPaint2.setShader(new RadialGradient(w * 0.88f, Math.max(clockBottom, h * 0.62f), w * 0.86f,
                0x553C2D68, 0x003C2D68, Shader.TileMode.CLAMP));
        invalidate();
    }

    private boolean updateClock() {
        long now = System.currentTimeMillis();
        Date date = new Date(now);
        String newDate = dateFormat.format(date);
        String newTime = timeFormat.format(date);
        boolean changed = false;
        if (!newDate.equals(dateText)) {
            dateText = newDate;
            changed = true;
        }
        if (!newTime.equals(timeText)) {
            timeText = newTime;
            changed = true;
        }
        boolean wifi = queryWifi();
        if (wifi != wifiConnected) {
            wifiConnected = wifi;
            changed = true;
        }
        return changed;
    }

    private boolean queryWifi() {
        try {
            ConnectivityManager cm = getContext().getSystemService(ConnectivityManager.class);
            if (cm == null) return false;
            Network network = cm.getActiveNetwork();
            if (network == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void updateBattery(Intent intent) {
        if (intent == null) return;
        int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        if (level >= 0 && scale > 0) {
            batteryLevel = Math.max(0, Math.min(100, Math.round(100f * level / scale)));
        }
        int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL;
        invalidate();
    }

    private void refreshNotifications() {
        listenerEnabled = HybridNotificationListener.isEnabled(getContext());
        List<HybridNotificationListener.Group> updated = HybridNotificationListener.snapshot();
        groups = updated == null ? Collections.emptyList() : updated;
        if (expandedPackage != null) {
            boolean found = false;
            for (HybridNotificationListener.Group g : groups) {
                if (g.packageName.equals(expandedPackage)) {
                    found = true;
                    break;
                }
            }
            if (!found) expandedPackage = null;
        }
        invalidate();
    }

    /** Pulse the padlock while the camera engine is scanning. */
    public void setFaceScanning(boolean scanning) {
        if (faceScanning == scanning) return;
        faceScanning = scanning;
        invalidate();
    }

    /** Smoothly opens the padlock and calls {@code finished} on the main thread. */
    public void animateUnlocked(Runnable finished) {
        if (unlocking) return;
        unlocking = true;
        faceScanning = false;
        if (dragAnimator != null) {
            dragAnimator.cancel();
            dragAnimator = null;
        }
        unlockAnimator = ValueAnimator.ofFloat(lockProgress, 1f);
        unlockAnimator.setDuration(430L);
        unlockAnimator.setInterpolator(new DecelerateInterpolator(1.6f));
        unlockAnimator.addUpdateListener(a -> {
            lockProgress = (float) a.getAnimatedValue();
            invalidate();
        });
        unlockAnimator.addListener(new android.animation.AnimatorListenerAdapter() {
            private boolean done;

            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                if (done) return;
                done = true;
                lockProgress = 1f;
                invalidate();
                if (finished != null) finished.run();
            }
        });
        unlockAnimator.start();
    }

    /** Returns to the locked state for a new screen-off/wake cycle. */
    public void resetLocked() {
        if (unlockAnimator != null) {
            unlockAnimator.cancel();
            unlockAnimator = null;
        }
        unlocking = false;
        lockProgress = 0f;
        faceScanning = false;
        dragOffset = 0f;
        dragging = false;
        pressedButton = BUTTON_NONE;
        expandedPackage = null;
        refreshNotifications();
        invalidate();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (unlocking) return true;
        float x = event.getX();
        float y = event.getY();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = x;
                downY = y;
                dragging = false;
                pressedButton = hitButton(x, y);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (pressedButton != BUTTON_NONE) {
                    float dx = x - downX;
                    float dy = y - downY;
                    if (dx * dx + dy * dy > dp(14f) * dp(14f)) pressedButton = BUTTON_NONE;
                } else {
                    float dy = y - downY;
                    if (dy < -dp(8f)) {
                        dragging = true;
                        dragOffset = Math.min(0f, dy);
                        invalidate();
                    }
                }
                return true;
            case MotionEvent.ACTION_UP:
                if (pressedButton != BUTTON_NONE) {
                    int button = pressedButton;
                    pressedButton = BUTTON_NONE;
                    if (hitButton(x, y) == button) activateButton(button);
                    invalidate();
                    return true;
                }
                float threshold = Math.min(height * 0.10f, dp(96f));
                if (dragging && dragOffset < -threshold) {
                    dragging = false;
                    dragOffset = 0f;
                    if (host != null) host.onUnlockRequested();
                    invalidate();
                    return true;
                }
                if (!dragging && Math.abs(x - downX) < dp(12f) && Math.abs(y - downY) < dp(12f)) {
                    handleTap(x, y);
                }
                dragging = false;
                if (dragOffset != 0f) animateDragBack();
                return true;
            case MotionEvent.ACTION_CANCEL:
                pressedButton = BUTTON_NONE;
                dragging = false;
                if (dragOffset != 0f) animateDragBack(); else invalidate();
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    private void animateDragBack() {
        if (dragAnimator != null) dragAnimator.cancel();
        dragAnimator = ValueAnimator.ofFloat(dragOffset, 0f);
        dragAnimator.setDuration(180L);
        dragAnimator.addUpdateListener(a -> {
            dragOffset = (float) a.getAnimatedValue();
            invalidate();
        });
        dragAnimator.start();
    }

    private int hitButton(float x, float y) {
        float r = buttonRadius + dp(8f);
        float dxTorch = x - torchX;
        float dyTorch = y - buttonCenterY;
        if (dxTorch * dxTorch + dyTorch * dyTorch <= r * r) return BUTTON_TORCH;
        float dxCamera = x - cameraX;
        float dyCamera = y - buttonCenterY;
        if (dxCamera * dxCamera + dyCamera * dyCamera <= r * r) return BUTTON_CAMERA;
        return BUTTON_NONE;
    }

    private void activateButton(int button) {
        if (button == BUTTON_TORCH) {
            if (!torch.toggle()) {
                android.widget.Toast.makeText(getContext(), R.string.hybrid_torch_unavailable,
                        android.widget.Toast.LENGTH_SHORT).show();
            }
        } else if (button == BUTTON_CAMERA) {
            if (host != null) host.onCameraRequested();
        }
    }

    private void handleTap(float x, float y) {
        if (hintRect != null && hintRect.contains(x, y)) {
            if (host != null) host.onNotificationSettingsRequested();
            return;
        }
        for (int i = cardHits.size() - 1; i >= 0; i--) {
            CardHit hit = cardHits.get(i);
            if (!hit.rect.contains(x, y)) continue;
            if (hit.item != null) {
                if (host != null) host.onNotificationIntent(hit.item.contentIntent);
                return;
            }
            if (hit.group != null && hit.group.items.size() > 1) {
                if (hit.group.packageName.equals(expandedPackage)) expandedPackage = null;
                else expandedPackage = hit.group.packageName;
                invalidate();
            }
            return;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (width <= 0 || height <= 0) return;
        canvas.drawRect(0, 0, width, height, bgPaint);
        canvas.drawRect(0, 0, width, height, glowPaint1);
        canvas.drawRect(0, 0, width, height, glowPaint2);

        float contentShift = dragOffset * 0.18f;
        canvas.save();
        canvas.translate(0f, contentShift);
        drawStatusIcons(canvas);
        drawLock(canvas);
        drawClockAndDate(canvas);
        drawNotifications(canvas);
        drawButtons(canvas);
        drawHomeBar(canvas);
        canvas.restore();

        if (faceScanning && !unlocking && attached && isAttachedToWindow()) {
            postInvalidateDelayed(70L);
        }
    }

    private void drawStatusIcons(Canvas canvas) {
        float cy = topInset + dp(5f);
        float right = width - dp(20f);
        float batW = dp(25f);
        float batH = dp(12f);
        float batLeft = right - batW;
        float batTop = cy - batH / 2f;

        int alpha = 225;
        statusPaint.setStyle(Paint.Style.STROKE);
        statusPaint.setStrokeWidth(dp(1.1f));
        statusPaint.setColor(Color.argb(alpha, 255, 255, 255));
        rect.set(batLeft, batTop, batLeft + batW, batTop + batH);
        canvas.drawRoundRect(rect, dp(3.2f), dp(3.2f), statusPaint);
        statusPaint.setStyle(Paint.Style.FILL);
        rect.set(batLeft + batW + dp(1.1f), batTop + batH * 0.28f,
                batLeft + batW + dp(3.1f), batTop + batH * 0.72f);
        canvas.drawRoundRect(rect, dp(1f), dp(1f), statusPaint);

        float innerPad = dp(1.8f);
        float fillW = (batW - innerPad * 2f) * (batteryLevel / 100f);
        if (fillW > 0f) {
            if (charging) statusPaint.setColor(Color.rgb(52, 199, 89));
            else statusPaint.setColor(Color.argb(alpha, 255, 255, 255));
            rect.set(batLeft + innerPad, batTop + innerPad,
                    batLeft + innerPad + Math.max(fillW, dp(1.5f)), batTop + batH - innerPad);
            canvas.drawRoundRect(rect, dp(1.4f), dp(1.4f), statusPaint);
        }

        float cursor = batLeft - dp(11f);
        if (wifiConnected) {
            float wcx = cursor - dp(8f);
            float wcy = cy + dp(4.5f);
            statusPaint.setColor(Color.argb(alpha, 255, 255, 255));
            statusPaint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(wcx, wcy, dp(1.6f), statusPaint);
            statusPaint.setStyle(Paint.Style.STROKE);
            statusPaint.setStrokeWidth(dp(1.65f));
            for (int i = 0; i < 3; i++) {
                float r = dp(4f + i * 3.2f);
                arcRect.set(wcx - r, wcy - r, wcx + r, wcy + r);
                canvas.drawArc(arcRect, 225f, 90f, false, statusPaint);
            }
            cursor = wcx - dp(14f);
        }

        float barBottom = cy + dp(5f);
        float barW = dp(2.4f);
        float barGap = dp(1.8f);
        for (int i = 0; i < 4; i++) {
            float barH = dp(4f + i * 2.3f);
            float left = cursor - (4 - i) * (barW + barGap);
            rect.set(left, barBottom - barH, left + barW, barBottom);
            statusPaint.setStyle(Paint.Style.FILL);
            statusPaint.setColor(Color.argb(alpha, 255, 255, 255));
            canvas.drawRoundRect(rect, dp(1.2f), dp(1.2f), statusPaint);
        }
    }

    private void drawLock(Canvas canvas) {
        float pulse = 1f;
        if (faceScanning && !unlocking) {
            float phase = (SystemClock.uptimeMillis() % 1400L) / 1400f;
            pulse = 0.78f + 0.22f * (0.5f + 0.5f * (float) Math.cos(phase * Math.PI * 2f));
        }
        int alpha = (int) (255 * pulse);
        lockPaint.setColor(Color.argb(alpha, 255, 255, 255));
        float p = Math.max(0f, Math.min(1f, lockProgress));
        float cx = width / 2f;
        float bodyW = dp(15f);
        float bodyH = dp(10f);
        float bodyTop = lockCenterY - bodyH * 0.15f;
        float radius = bodyW * 0.35f;

        // Shackle first, behind the body; rotates open around its left leg as p grows.
        lockPaint.setStyle(Paint.Style.STROKE);
        lockPaint.setStrokeWidth(dp(2.1f));
        float shackleBaseY = bodyTop + dp(1.5f);
        canvas.save();
        canvas.translate(cx - radius, shackleBaseY);
        canvas.rotate(-32f * p);
        canvas.translate(-(cx - radius), -shackleBaseY);
        canvas.translate(0f, -dp(3.2f) * p);
        path.reset();
        path.moveTo(cx - radius, shackleBaseY);
        path.lineTo(cx - radius, bodyTop - radius);
        arcRect.set(cx - radius, bodyTop - radius * 2f, cx + radius, bodyTop);
        path.arcTo(arcRect, 180f, 180f, false);
        path.lineTo(cx + radius, shackleBaseY);
        canvas.drawPath(path, lockPaint);
        canvas.restore();

        lockPaint.setStyle(Paint.Style.FILL);
        rect.set(cx - bodyW / 2f, bodyTop, cx + bodyW / 2f, bodyTop + bodyH);
        canvas.drawRoundRect(rect, dp(3.4f), dp(3.4f), lockPaint);
    }

    private void drawClockAndDate(Canvas canvas) {
        canvas.drawText(dateText, width / 2f, dateBaseline, datePaint);
        canvas.drawText(timeText, width / 2f, clockBaseline, clockPaint);
    }

    private void drawButtons(Canvas canvas) {
        drawRoundButton(canvas, torchX, BUTTON_TORCH, torchIcon, torchOn, true);
        drawRoundButton(canvas, cameraX, BUTTON_CAMERA, cameraIcon, false, false);
    }

    private void drawRoundButton(Canvas canvas, float cx, int which, Drawable icon,
                                 boolean active, boolean torchButton) {
        float r = buttonRadius;
        if (pressedButton == which) r *= 0.94f;
        boolean dimmed = torchButton && !torchAvailable && !torchOn;
        if (active) {
            buttonPaint.setStyle(Paint.Style.FILL);
            buttonPaint.setColor(Color.argb(242, 255, 255, 255));
            canvas.drawCircle(cx, buttonCenterY, r, buttonPaint);
        } else {
            buttonPaint.setStyle(Paint.Style.FILL);
            buttonPaint.setColor(getContext().getColor(R.color.hybrid_lock_button));
            canvas.drawCircle(cx, buttonCenterY, r, buttonPaint);
            buttonStroke.setStyle(Paint.Style.STROKE);
            buttonStroke.setStrokeWidth(dp(1f));
            buttonStroke.setColor(getContext().getColor(R.color.hybrid_lock_button_stroke));
            canvas.drawCircle(cx, buttonCenterY, r, buttonStroke);
        }
        if (icon != null) {
            int tint = active ? Color.rgb(18, 18, 20) : Color.argb(dimmed ? 130 : 255, 255, 255, 255);
            float size = dp(25f);
            int left = Math.round(cx - size / 2f);
            int top = Math.round(buttonCenterY - size / 2f);
            icon.setBounds(left, top, left + Math.round(size), top + Math.round(size));
            icon.setTint(tint);
            icon.setAlpha(255);
            icon.draw(canvas);
        }
    }

    private void drawHomeBar(Canvas canvas) {
        float barW = dp(134f);
        float barH = dp(5f);
        float bottom = height - bottomInset - dp(9f);
        rect.set(width / 2f - barW / 2f, bottom - barH, width / 2f + barW / 2f, bottom);
        canvas.drawRoundRect(rect, barH / 2f, barH / 2f, barPaint);
    }

    private void drawNotifications(Canvas canvas) {
        cardHits.clear();
        hintRect = null;
        if (width <= 0 || height <= 0) return;
        float left = dp(16f);
        float right = width - dp(16f);
        float cardWidth = right - left;
        float gap = dp(10f);
        float maxBottom = height - bottomInset - dp(96f);
        float minTop = Math.max(topInset + dp(78f), height * 0.42f);
        float available = Math.max(dp(80f), maxBottom - minTop);

        if (groups.isEmpty()) {
            if (!listenerEnabled) {
                String label = getContext().getString(R.string.hybrid_notifications_enable);
                float textW = hintPaint.measureText(label);
                float pillW = Math.min(cardWidth, textW + dp(42f));
                float pillH = dp(42f);
                float l = width / 2f - pillW / 2f;
                float t = maxBottom - pillH;
                rect.set(l, t, l + pillW, t + pillH);
                cardPaint.setColor(getContext().getColor(R.color.hybrid_lock_card));
                canvas.drawRoundRect(rect, dp(21f), dp(21f), cardPaint);
                canvas.drawRoundRect(rect, dp(21f), dp(21f), cardStroke);
                Paint.FontMetrics fm = hintPaint.getFontMetrics();
                float baseline = t + pillH / 2f - (fm.ascent + fm.descent) / 2f;
                canvas.drawText(label, width / 2f, baseline, hintPaint);
                hintRect = new RectF(rect);
            }
            return;
        }

        List<CardSpec> specs = buildSpecs(cardWidth);
        if (specs.isEmpty()) return;
        float total = 0f;
        for (int i = 0; i < specs.size(); i++) {
            total += specs.get(i).footprint;
            if (i > 0) total += gap;
        }
        while (specs.size() > 1 && total > available) {
            CardSpec removed = specs.remove(specs.size() - 1);
            total -= removed.footprint + gap;
        }
        float startY = Math.max(minTop, maxBottom - total);
        float y = startY;
        for (int i = 0; i < specs.size(); i++) {
            CardSpec spec = specs.get(i);
            if (y + spec.footprint > maxBottom + dp(2f) && i > 0) break;
            drawCard(canvas, spec, left, right, y);
            y += spec.footprint + gap;
        }
    }

    private List<CardSpec> buildSpecs(float cardWidth) {
        List<CardSpec> specs = new ArrayList<>();
        if (groups == null) return specs;
        int textWidth = Math.max(1, Math.round(cardWidth - dp(28f)));
        for (HybridNotificationListener.Group group : groups) {
            if (group == null || group.items.isEmpty()) continue;
            boolean expanded = group.items.size() > 1 && group.packageName.equals(expandedPackage);
            CardSpec spec = new CardSpec(group, expanded);
            float contentHeight = 0f;
            if (expanded) {
                int limit = Math.min(3, group.items.size());
                for (int i = 0; i < limit; i++) {
                    HybridNotificationListener.Item item = group.items.get(i);
                    spec.expandedItems.add(item);
                    StaticLayout tl = buildLayout(item.title, titlePaint, textWidth, 1);
                    StaticLayout bl = item.text != null && item.text.length() > 0
                            ? buildLayout(item.text, bodyPaint, textWidth, 2) : null;
                    spec.expandedTitles.add(tl);
                    spec.expandedBodies.add(bl);
                    contentHeight += tl.getHeight();
                    if (bl != null) contentHeight += dp(2f) + bl.getHeight();
                    if (i > 0) contentHeight += dp(8f);
                }
                int remaining = group.items.size() - limit;
                if (remaining > 0) {
                    spec.moreText = getContext().getString(R.string.hybrid_notification_more, remaining);
                    contentHeight += dp(17f);
                }
            } else {
                HybridNotificationListener.Item latest = group.items.get(0);
                spec.latestTitle = buildLayout(latest.title, titlePaint, textWidth, 1);
                spec.latestBody = latest.text != null && latest.text.length() > 0
                        ? buildLayout(latest.text, bodyPaint, textWidth, 2) : null;
                contentHeight = spec.latestTitle.getHeight();
                if (spec.latestBody != null) contentHeight += dp(2f) + spec.latestBody.getHeight();
            }
            float base = dp(10f) + dp(24f) + dp(6f) + contentHeight + dp(10f);
            spec.cardHeight = base;
            if (!expanded && group.items.size() > 1) {
                spec.extraStack = dp(5f);
            }
            spec.footprint = base + spec.extraStack;
            specs.add(spec);
            if (specs.size() >= 4) break;
        }
        return specs;
    }

    private static StaticLayout buildLayout(CharSequence text, TextPaint paint, int width, int maxLines) {
        CharSequence source = text == null ? "" : text;
        return StaticLayout.Builder.obtain(source, 0, source.length(), paint, Math.max(1, width))
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setIncludePad(false)
                .setLineSpacing(0f, 1.06f)
                .setMaxLines(maxLines)
                .setEllipsize(TextUtils.TruncateAt.END)
                .setEllipsizedWidth(Math.max(1, width))
                .build();
    }

    private void drawCard(Canvas canvas, CardSpec spec, float left, float right, float top) {
        float cardBottom = top + spec.cardHeight;
        float radius = dp(22f);
        if (spec.extraStack > 0f) {
            float sx = dp(7f);
            rect.set(left + sx, top + dp(5f), right - sx, cardBottom + dp(5f));
            canvas.drawRoundRect(rect, radius, radius, stackPaint);
        }
        rect.set(left, top, right, cardBottom);
        cardPaint.setColor(getContext().getColor(R.color.hybrid_lock_card));
        canvas.drawRoundRect(rect, radius, radius, cardPaint);
        canvas.drawRoundRect(rect, radius, radius, cardStroke);

        float padX = dp(14f);
        float iconSize = dp(22f);
        float ix = left + padX;
        float iy = top + dp(11f);
        Drawable icon = spec.group.appIcon;
        if (icon == null) icon = appIcons.get(spec.group.packageName);
        if (icon != null) {
            appIcons.put(spec.group.packageName, icon);
            canvas.save();
            path.reset();
            path.addRoundRect(new RectF(ix, iy, ix + iconSize, iy + iconSize),
                    dp(5.5f), dp(5.5f), Path.Direction.CW);
            canvas.clipPath(path);
            icon.setBounds(Math.round(ix), Math.round(iy),
                    Math.round(ix + iconSize), Math.round(iy + iconSize));
            icon.draw(canvas);
            canvas.restore();
        } else {
            buttonPaint.setStyle(Paint.Style.FILL);
            buttonPaint.setColor(Color.argb(50, 255, 255, 255));
            rect.set(ix, iy, ix + iconSize, iy + iconSize);
            canvas.drawRoundRect(rect, dp(5.5f), dp(5.5f), buttonPaint);
            String letter = firstLetter(spec.group.appLabel);
            titlePaint.setTextAlign(Paint.Align.CENTER);
            Paint.FontMetrics lfm = titlePaint.getFontMetrics();
            float lbase = iy + iconSize / 2f - (lfm.ascent + lfm.descent) / 2f;
            canvas.drawText(letter, ix + iconSize / 2f, lbase, titlePaint);
            titlePaint.setTextAlign(Paint.Align.LEFT);
        }

        float headerCenterY = top + dp(10f) + dp(12f);
        Paint.FontMetrics afm = appPaint.getFontMetrics();
        float appBaseline = headerCenterY - (afm.ascent + afm.descent) / 2f;
        float timeReserve = dp(62f);
        float labelX = ix + iconSize + dp(8f);
        float labelMax = Math.max(dp(20f), right - padX - timeReserve - labelX);
        CharSequence label = spec.group.appLabel == null ? spec.group.packageName : spec.group.appLabel;
        if (spec.group.items.size() > 1) label = label + " · " + spec.group.items.size();
        CharSequence fitted = TextUtils.ellipsize(label, appPaint, labelMax, TextUtils.TruncateAt.END);
        canvas.drawText(fitted, 0, fitted.length(), labelX, appBaseline, appPaint);

        String when = formatRelative(spec.group.timestamp);
        canvas.drawText(when, right - padX, appBaseline, timePaint);

        float x = left + padX;
        float y = top + dp(10f) + dp(24f) + dp(6f);
        float cardHitLeft = left;
        float cardHitTop = top;
        float cardHitRight = right;
        float cardHitBottom = cardBottom;

        if (spec.expanded) {
            cardHits.add(new CardHit(new RectF(left, top, right, y), spec.group, null));
            float dividerX1 = left + padX;
            float dividerX2 = right - padX;
            for (int i = 0; i < spec.expandedItems.size(); i++) {
                if (i > 0) {
                    y += dp(8f);
                    statusPaint.setStyle(Paint.Style.STROKE);
                    statusPaint.setStrokeWidth(1f);
                    statusPaint.setColor(Color.argb(24, 255, 255, 255));
                    canvas.drawLine(dividerX1, y, dividerX2, y, statusPaint);
                }
                float itemTop = y - dp(2f);
                StaticLayout tl = spec.expandedTitles.get(i);
                canvas.save();
                canvas.translate(x, y);
                tl.draw(canvas);
                canvas.restore();
                y += tl.getHeight();
                StaticLayout bl = spec.expandedBodies.get(i);
                if (bl != null) {
                    y += dp(2f);
                    canvas.save();
                    canvas.translate(x, y);
                    bl.draw(canvas);
                    canvas.restore();
                    y += bl.getHeight();
                }
                HybridNotificationListener.Item item = spec.expandedItems.get(i);
                if (item.contentIntent != null) {
                    cardHits.add(new CardHit(new RectF(left, itemTop, right, y + dp(2f)),
                            spec.group, item));
                }
            }
            if (spec.moreText != null) {
                y += dp(4f);
                Paint.FontMetrics tmf = bodyPaint.getFontMetrics();
                float baseline = y - tmf.ascent;
                canvas.drawText(spec.moreText, x, baseline, bodyPaint);
            }
        } else {
            canvas.save();
            canvas.translate(x, y);
            spec.latestTitle.draw(canvas);
            canvas.restore();
            y += spec.latestTitle.getHeight();
            if (spec.latestBody != null) {
                y += dp(2f);
                canvas.save();
                canvas.translate(x, y);
                spec.latestBody.draw(canvas);
                canvas.restore();
                y += spec.latestBody.getHeight();
            }
            HybridNotificationListener.Item target = spec.group.items.size() == 1
                    ? spec.group.items.get(0) : null;
            cardHits.add(new CardHit(new RectF(cardHitLeft, cardHitTop, cardHitRight, cardHitBottom),
                    spec.group, target));
        }
    }

    private static String firstLetter(CharSequence label) {
        if (label == null) return "?";
        String text = label.toString().trim();
        if (text.isEmpty()) return "?";
        return text.substring(0, 1).toUpperCase(Locale.getDefault());
    }

    private String formatRelative(long timestamp) {
        long diff = System.currentTimeMillis() - timestamp;
        if (diff < 0L) diff = 0L;
        if (diff < 60_000L) return getContext().getString(R.string.hybrid_notification_now);
        if (diff < 3_600_000L) {
            return getContext().getString(R.string.hybrid_notification_minutes, diff / 60_000L);
        }
        if (diff < 86_400_000L) {
            return getContext().getString(R.string.hybrid_notification_hours, diff / 3_600_000L);
        }
        return shortTimeFormat.format(new Date(timestamp));
    }

    private static final class CardHit {
        final RectF rect;
        final HybridNotificationListener.Group group;
        final HybridNotificationListener.Item item;

        CardHit(RectF rect, HybridNotificationListener.Group group,
                HybridNotificationListener.Item item) {
            this.rect = rect;
            this.group = group;
            this.item = item;
        }
    }

    private static final class CardSpec {
        final HybridNotificationListener.Group group;
        final boolean expanded;
        final List<HybridNotificationListener.Item> expandedItems = new ArrayList<>();
        final List<StaticLayout> expandedTitles = new ArrayList<>();
        final List<StaticLayout> expandedBodies = new ArrayList<>();
        StaticLayout latestTitle;
        StaticLayout latestBody;
        String moreText;
        float cardHeight;
        float extraStack;
        float footprint;

        CardSpec(HybridNotificationListener.Group group, boolean expanded) {
            this.group = group;
            this.expanded = expanded;
        }
    }
}
