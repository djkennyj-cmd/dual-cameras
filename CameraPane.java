package com.carcams.dualview;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.TextureView;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * One camera window: the live picture (kept at its true shape, centred, never stretched),
 * a FRONT/REAR label in the corner, and a status line while there's no picture.
 */
class CameraPane extends FrameLayout {

    final TextureView texture;
    private final TextView label;
    private final TextView status;
    private int aspectW = 16, aspectH = 9;
    private boolean mirrored = false;

    CameraPane(Context c) {
        super(c);
        setBackgroundColor(Color.BLACK);

        texture = new TextureView(c);
        addView(texture);

        status = new TextView(c);
        status.setTextColor(0xFFBBBBBB);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        status.setGravity(Gravity.CENTER);
        addView(status, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        label = new TextView(c);
        label.setTextColor(Color.WHITE);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        int p = dp(8);
        label.setPadding(p, dp(4), p, dp(4));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0x99000000);
        bg.setCornerRadius(dp(6));
        label.setBackground(bg);
        LayoutParams lp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        lp.setMargins(dp(10), dp(10), 0, 0);
        addView(label, lp);
    }

    void setLabel(String text) { label.setText(text); }

    /** Shows a message over the picture area; null hides it. */
    void setStatus(String text) {
        status.setText(text == null ? "" : text);
        status.setVisibility(text == null ? GONE : VISIBLE);
    }

    void setAspect(int w, int h) {
        if (w <= 0 || h <= 0) return;
        aspectW = w; aspectH = h;
        requestLayout();
    }

    void setMirrored(boolean m) {
        mirrored = m;
        texture.setScaleX(m ? -1f : 1f);
    }

    boolean isMirrored() { return mirrored; }

    /** Thin outline, used for the small picture-in-picture window. */
    void setOutlined(boolean on) {
        if (on) {
            GradientDrawable d = new GradientDrawable();
            d.setColor(Color.BLACK);
            d.setStroke(dp(2), 0xCCFFFFFF);
            setBackground(d);
            setPadding(dp(2), dp(2), dp(2), dp(2));
        } else {
            setBackgroundColor(Color.BLACK);
            setPadding(0, 0, 0, 0);
        }
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        // Fit the picture inside the pane at the camera's real shape (letterboxed).
        int pw = (r - l) - getPaddingLeft() - getPaddingRight();
        int ph = (b - t) - getPaddingTop() - getPaddingBottom();
        if (pw <= 0 || ph <= 0) return;
        int w = pw, h = pw * aspectH / aspectW;
        if (h > ph) { h = ph; w = ph * aspectW / aspectH; }
        int x = getPaddingLeft() + (pw - w) / 2, y = getPaddingTop() + (ph - h) / 2;
        texture.layout(x, y, x + w, y + h);
        // Mirroring flips around the view's centre, which needs the pivot after resizing.
        texture.setPivotX(w / 2f);
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }
}
