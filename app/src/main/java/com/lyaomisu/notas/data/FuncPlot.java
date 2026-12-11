package com.lyaomisu.notas.data;

import java.util.ArrayList;
import java.util.List;

/**
 * Una gráfica independiente de la hoja: su plano físico, su rango matemático
 * y las funciones que dibuja. Una nota puede tener varias gráficas, cada una
 * colocada en un lugar distinto de la hoja.
 */
public final class FuncPlot {

    public long id;

    /** Plano físico en coords de mundo (x0, x1, y0, y1); x1>x0, y1>y0. */
    public float[] plane = new float[] { 0f, 768f, 0f, 1024f };

    /** Rango matemático evaluado (rx0, rx1, ry0, ry1); se mapea/estira al
     *  plano de arriba. Por defecto −10–10 en ambos ejes: los ejes x e y
     *  se cruzan en el 0, justo en el centro del plano. */
    public float[] range = new float[] { -10f, 10f, -10f, 10f };

    /** true si el rango está fijado: el botón Graficar y los
     *  reposicionamientos del plano NO lo pisan. */
    public boolean rangeSet = true;

    /** Funciones dibujadas dentro de este plano (cada una con su color). */
    public final List<FunctionItem> funcs = new ArrayList<>();

    public FuncPlot() {}

    /** Copia profunda (los planos/rangos se mutan al mover con el lazo). */
    public FuncPlot copy() {
        FuncPlot p = new FuncPlot();
        p.id = id;
        p.plane = plane.clone();
        p.range = range.clone();
        p.rangeSet = rangeSet;
        p.funcs.addAll(funcs);
        return p;
    }

    /** Lista de gráficas copiada en profundidad. */
    public static List<FuncPlot> copyAll(List<FuncPlot> plots) {
        List<FuncPlot> out = new ArrayList<>();
        if (plots != null) {
            for (int i = 0; i < plots.size(); i++) out.add(plots.get(i).copy());
        }
        return out;
    }
}