package com.lyaomisu.notas.prefs;

import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.Build;
import android.os.LocaleList;

import java.util.Locale;

/**
 * Aplica el idioma elegido por el usuario (sistema / espanol / ingles) a los
 * recursos de la app.
 *
 *  - API 25+: se crea un contexto aislado con createConfigurationContext,
 *    sin tocar los recursos globales del proceso.
 *  - API 23-24 (minSdk): createConfigurationContext no existe, asi que se
 *    actualiza la configuracion global de los recursos (unico mecanismo
 *    disponible). Locale.getDefault() no se ve afectado por ese update, por
 *    eso sirve para restaurar el idioma del sistema al modo "automatico".
 *
 * Se usa desde InkNoteActivity.attachBaseContext: cada recreacion de la
 * actividad vuelve a aplicar el idioma vigente.
 */
public final class LocaleHelper {

    private LocaleHelper() {}

    /** Envuelve el contexto base con el idioma configurado. */
    public static Context wrap(Context base) {
        int mode = AppSettings.get(base).language();
        if (Build.VERSION.SDK_INT >= 25) {
            if (mode == 0) return base; // seguir al sistema
            Configuration cfg = new Configuration(base.getResources().getConfiguration());
            cfg.setLocales(new LocaleList(locale(mode)));
            return base.createConfigurationContext(cfg);
        }
        Resources res = base.getResources();
        Configuration cfg = res.getConfiguration();
        cfg.locale = mode == 0 ? Locale.getDefault() : locale(mode);
        res.updateConfiguration(cfg, res.getDisplayMetrics());
        return base;
    }

    private static Locale locale(int mode) {
        return mode == 2 ? Locale.ENGLISH : new Locale("es");
    }
}