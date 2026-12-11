package com.lyaomisu.notas.prefs;

import android.content.Context;
import android.content.SharedPreferences;

/** Ajustes persistentes de la app (modo oscuro, etc). */
public final class AppSettings {

    private static final String FILE = "notas_prefs";
    private static final String KEY_DARK = "dark_mode";
    private static final String KEY_PALM = "palm_rejection";
    private static final String KEY_LAST_PAPER = "last_paper";
    private static final String KEY_LAST_CANVAS = "last_canvas";
    private static final String KEY_PEN_ACTION = "pen_button_action";
    private static final String KEY_ERASER_RADIUS = "eraser_radius_dp";
    private static final String KEY_ORIENTATION = "orientation_mode";
    private static final String KEY_LANGUAGE = "language_mode";
    private static final String KEY_DOCK_PREFIX = "dock_action_";

    private static AppSettings instance;
    private final SharedPreferences sp;

    private AppSettings(Context c) {
        sp = c.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public static synchronized AppSettings get(Context c) {
        if (instance == null) instance = new AppSettings(c);
        return instance;
    }

    public boolean isDark() { return sp.getBoolean(KEY_DARK, false); }

    public void setDark(boolean v) {
        sp.edit().putBoolean(KEY_DARK, v).apply();
    }

    public boolean isPalmRejection() { return sp.getBoolean(KEY_PALM, true); }

    public void setPalmRejection(boolean v) {
        sp.edit().putBoolean(KEY_PALM, v).apply();
    }

    /** Ultimo fondo de papel usado al crear una nota (PaperRenderer.STYLE_*). */
    public int lastPaper() { return sp.getInt(KEY_LAST_PAPER, 0); }

    public void setLastPaper(int v) {
        sp.edit().putInt(KEY_LAST_PAPER, v).apply();
    }

    /** Ultimo formato de lienzo usado (Note.CANVAS_*). */
    public int lastCanvas() { return sp.getInt(KEY_LAST_CANVAS, 0); }

    public void setLastCanvas(int v) {
        sp.edit().putInt(KEY_LAST_CANVAS, v).apply();
    }

    /** Accion del boton secundario del lapiz (PenConfig.ACTION_*). */
    public int penAction() {
        return sp.getInt(KEY_PEN_ACTION, com.lyaomisu.notas.config.PenConfig.ACTION_ERASER);
    }

    public void setPenAction(int v) {
        sp.edit().putInt(KEY_PEN_ACTION, v).apply();
    }

    /** Radio del borrador en dp; 0 = automatico. */
    public float eraserRadiusDp() { return sp.getFloat(KEY_ERASER_RADIUS, 0f); }

    public void setEraserRadiusDp(float v) {
        sp.edit().putFloat(KEY_ERASER_RADIUS, v).apply();
    }

    /** 0 = seguir al sistema, 1 = vertical, 2 = horizontal. */
    public int orientation() { return sp.getInt(KEY_ORIENTATION, 0); }

    public void setOrientation(int v) {
        sp.edit().putInt(KEY_ORIENTATION, v).apply();
    }

    /** 0 = idioma del sistema, 1 = espanol, 2 = ingles. */
    public int language() { return sp.getInt(KEY_LANGUAGE, 0); }

    public void setLanguage(int v) {
        sp.edit().putInt(KEY_LANGUAGE, v).apply();
    }

    /** Accion asignada a un boton de la barra; def es el valor de fabrica. */
    public int dockAction(int slot, int def) {
        return sp.getInt(KEY_DOCK_PREFIX + slot, def);
    }

    public void setDockAction(int slot, int action) {
        sp.edit().putInt(KEY_DOCK_PREFIX + slot, action).apply();
    }
}
