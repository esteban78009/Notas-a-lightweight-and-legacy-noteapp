package com.lyaomisu.notas;

import android.content.Context;

/**
 * Acceso a cadenas traducibles desde codigo que no tiene Context propio
 * (mensajes del parser de funciones, etc.).
 *
 * Se inicializa una sola vez con la aplicacion (ver NotasApp) y siempre
 * devuelve el texto del idioma elegido por el usuario (ver LocaleHelper).
 */
public final class L10n {

    private static Context app;

    private L10n() {}

    /** Guarda el contexto tal cual (sin getApplicationContext()): en API 25+
     *  el contexto envuelto por LocaleHelper es el unico que lleva el
     *  idioma elegido. Se re-inicializa en cada attachBaseContext. */
    public static void init(Context c) {
        app = c;
    }

    public static String str(int resId, Object... args) {
        if (args.length == 0) return app.getString(resId);
        return app.getString(resId, args);
    }
}