package com.lyaomisu.notas;

import android.app.Application;

/**
 * Proceso de la app. Solo registra el contexto global para L10n, que lo
 * usan los mensajes de error del parser de funciones (codigo sin Context).
 */
public final class NotasApp extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        L10n.init(this);
    }
}