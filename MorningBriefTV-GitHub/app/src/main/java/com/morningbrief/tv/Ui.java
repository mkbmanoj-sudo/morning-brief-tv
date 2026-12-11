package com.morningbrief.tv;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.View;

/** Small drawing helpers shared by the home screen and its rows. */
final class Ui {
    private Ui() {}

    static final int BG = 0xFF0B1018;
    static final int CARD = 0xFF1B2336;
    static final int ACCENT = 0xFFF2C14E;

    /** What the big preview at the top shows when an item is focused. */
    static final class Hero {
        final String eyebrow, title, meta, hint;
        /** Backdrop pictures to try in order (https only); null for none. */
        final String[] backdrops;

        Hero(String eyebrow, String title, String meta, String hint, String... backdrops) {
            this.eyebrow = eyebrow == null ? "" : eyebrow;
            this.title = title == null ? "" : title;
            this.meta = meta == null ? "" : meta;
            this.hint = hint == null ? "" : hint;
            this.backdrops = backdrops == null || backdrops.length == 0 ? null : backdrops;
        }
    }

    static void setHero(View v, Hero h) { v.setTag(R.id.hero_info, h); }

    static Hero heroOf(View v) {
        for (View p = v; p != null; p = p.getParent() instanceof View ? (View) p.getParent() : null) {
            Object t = p.getTag(R.id.hero_info);
            if (t instanceof Hero) return (Hero) t;
        }
        return null;
    }

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable rounded(Context c, int color, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(c, radiusDp));
        return d;
    }

    /** A thin outline that turns into a white ring when focused. */
    static Drawable ring(Context c, float radiusDp) {
        GradientDrawable on = new GradientDrawable();
        on.setColor(0x00000000);
        on.setCornerRadius(dp(c, radiusDp));
        on.setStroke(dp(c, 2), 0xFFFFFFFF);
        GradientDrawable off = new GradientDrawable();
        off.setColor(0x00000000);
        off.setCornerRadius(dp(c, radiusDp));
        off.setStroke(Math.max(1, dp(c, 0.5f)), 0xFF334155);
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[] {android.R.attr.state_focused}, on);
        s.addState(new int[] {}, off);
        return s;
    }

    /** Grows the item a little when focused, the way TV home screens do. */
    static void focusGrow(View v, float scale) {
        v.setOnFocusChangeListener((view, has) -> view.animate()
                .scaleX(has ? scale : 1f).scaleY(has ? scale : 1f)
                .translationZ(has ? dp(view.getContext(), 6) : 0).setDuration(140).start());
    }
}
