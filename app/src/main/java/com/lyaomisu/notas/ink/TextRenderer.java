package com.lyaomisu.notas.ink;

import android.graphics.Canvas;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;

import com.lyaomisu.notas.data.TextItem;

/** Dibujo y medida de texto real con fuentes del sistema. Sin dependencias. */
public final class TextRenderer {

    private TextRenderer() {}

    public static TextPaint paint(TextItem t) {
        TextPaint p = new TextPaint(TextPaint.ANTI_ALIAS_FLAG);
        p.setColor(t.color);
        p.setTextSize(t.size);
        p.setTypeface(typeface(t));
        return p;
    }

    public static Typeface typeface(TextItem t) {
        Typeface base;
        switch (t.font) {
            case TextItem.FONT_SERIF: base = Typeface.SERIF; break;
            case TextItem.FONT_MONO: base = Typeface.MONOSPACE; break;
            default: base = Typeface.SANS_SERIF; break;
        }
        boolean bold = t.style == TextItem.STYLE_BOLD
                || t.style == TextItem.STYLE_BOLD_ITALIC;
        boolean italic = t.style == TextItem.STYLE_ITALIC
                || t.style == TextItem.STYLE_BOLD_ITALIC;
        int style = (bold ? Typeface.BOLD : 0) | (italic ? Typeface.ITALIC : 0);
        return Typeface.create(base, style);
    }

    @SuppressWarnings("deprecation")
    public static StaticLayout layout(TextItem t) {
        TextPaint p = paint(t);
        return new StaticLayout(t.text, p, Math.max(1, (int) Math.ceil(t.width)),
                Layout.Alignment.ALIGN_NORMAL, 1.08f, 0f, true);
    }

    public static int height(TextItem t) {
        return layout(t).getHeight();
    }

    public static void draw(Canvas c, TextItem t, StaticLayout cached) {
        StaticLayout l = cached != null ? cached : layout(t);
        int save = c.save();
        c.translate(t.x, t.y);
        l.draw(c);
        c.restoreToCount(save);
    }
}
