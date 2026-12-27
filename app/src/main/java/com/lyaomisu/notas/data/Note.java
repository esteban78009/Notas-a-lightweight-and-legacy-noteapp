package com.lyaomisu.notas.data;

import com.lyaomisu.notas.data.PageImage;
import com.lyaomisu.notas.data.TextItem;
import com.lyaomisu.notas.ink.StrokeList;

import java.util.ArrayList;
import java.util.List;

/** Una hoja/nota: identidad, titulo, fondo y todo su contenido. */
public final class Note {

    /** Paginas horizontales (apanaje completo): lienzo continuo vertical. */
    public static final int CANVAS_LANDSCAPE = 0;
    /** Paginas verticales (portaRetrato): franja mas angosta, centrada. */
    public static final int CANVAS_PORTRAIT = 1;
    /** Lienzo libre: sin hojas ni bordes, se dibuja en cualquier direccion. */
    public static final int CANVAS_FREE = 2;

    public final int id;
    public String title;
    /** PaperRenderer.STYLE_* */
    public int background = 0;
    /** CANVAS_LANDSCAPE / CANVAS_PORTRAIT / CANVAS_FREE */
    public int canvas = CANVAS_LANDSCAPE;
    /** Milisegundos de la ultima vez que se abrio (para ordenar "recientes"). */
    public long lastOpened;
    public final StrokeList strokes = new StrokeList();
    public final List<PageImage> images = new ArrayList<>();
    public final List<TextItem> texts = new ArrayList<>();
    /** Gráficas de la hoja: cada una con su plano, su rango y sus funciones.
     *  Una nota puede tener varias, colocadas en distintos lugares. */
    public final List<FuncPlot> plots = new ArrayList<>();

    public Note(int id, String title) {
        this.id = id;
        this.title = title;
    }
}
