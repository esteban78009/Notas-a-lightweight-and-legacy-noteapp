package com.lyaomisu.notas.ui;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.SeekBar;
import android.widget.TextView;

import com.lyaomisu.notas.R;
import com.lyaomisu.notas.config.PenConfig;
import com.lyaomisu.notas.ink.StrokeList;
import com.lyaomisu.notas.prefs.AppSettings;

/**
 * Barra de herramientas flotante con iconos. Solo conoce PenConfig, el
 * historial de trazos y un callback para agregar hoja. Los menus de notas,
 * ajustes y PDF viven en la Activity (composicion root).
 */
public final class ToolbarController implements PenConfig.Listener {

    public interface Actions {
        void onBackground();
    }

    private final Context ctx;
    private final PenConfig config;
    private final Actions actions;
    private StrokeList strokes;

    private final LinearLayout dock;
    private final ImageButton btnPen;
    private final ImageButton btnEraser;
    private final ImageButton btnLasso;
    private final ImageButton btnText;
    private final ImageButton btnShape;
    private final ImageButton btnSize;
    private final ImageButton btnUndo;
    private final ImageButton btnRedo;
    private final ImageButton btnBackground;
    private final View colorWrap;
    private final GradientDrawable colorDotDraw;
    private final View colorDot;

    // Acciones de la barra: 10 botones; el usuario puede reasignarlas con
    // una pulsacion larga y se guardan en AppSettings.
    private static final int[] DEFAULT_DOCK_ACTIONS = {
            PenConfig.ACTION_PEN, PenConfig.ACTION_ERASER, PenConfig.ACTION_LASSO,
            PenConfig.ACTION_TEXT, PenConfig.ACTION_SHAPE, PenConfig.ACTION_COLOR,
            PenConfig.ACTION_SIZE, PenConfig.ACTION_UNDO, PenConfig.ACTION_REDO,
            PenConfig.ACTION_BACKGROUND,
    };
    private static final int DOCK_SLOTS = DEFAULT_DOCK_ACTIONS.length;
    private final int[] dockActions = new int[DOCK_SLOTS];
    private final View[] dockViews = new View[DOCK_SLOTS];

    private boolean dark;

    private TextView[] texChips = new TextView[4];
    private View widthPreview;
    private SeekBar widthBar;
    private PopupWindow sizePopup;
    private PopupWindow shapePopup;

    // OJO: el parametro NO se llama "strokes": si se llamara asi, los lambdas
    // de los botones (v -> strokes.undo()) capturarian el parametro (final
    // effectively) en vez del campo, y el undo quedaria congelado en la lista
    // de la nota que estuviera abierta al construir el toolbar: al cambiar de
    // nota el boton seguia deshariendo sobre la lista vieja.
    public ToolbarController(LinearLayout dock, PenConfig config, StrokeList initialStrokes,
                             boolean dark, Actions actions) {
        this.dock = dock;
        this.ctx = dock.getContext();
        this.config = config;
        this.strokes = initialStrokes;
        this.actions = actions;
        this.dark = dark;

        AppSettings prefs = AppSettings.get(ctx);
        for (int i = 0; i < DOCK_SLOTS; i++) {
            dockActions[i] = prefs.dockAction(i, DEFAULT_DOCK_ACTIONS[i]);
        }

        dock.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                UiKit.surfaceSolid(dark)));

        // ---- lapiz / borrador / lazo / texto ----
        btnPen = UiKit.iconButton(ctx, R.drawable.ic_pen, 46);
        btnEraser = UiKit.iconButton(ctx, R.drawable.ic_eraser, 46);
        btnLasso = UiKit.iconButton(ctx, R.drawable.ic_lasso, 46);
        btnText = UiKit.iconButton(ctx, R.drawable.ic_text, 46);
        btnShape = UiKit.iconButton(ctx, R.drawable.ic_shape, 46);
        dock.addView(btnPen);
        dock.addView(btnEraser);
        dock.addView(btnLasso);
        dock.addView(btnText);
        dock.addView(btnShape);
        dock.addView(divider());
        dockViews[0] = btnPen;
        dockViews[1] = btnEraser;
        dockViews[2] = btnLasso;
        dockViews[3] = btnText;
        dockViews[4] = btnShape;

        // ---- color: icono con un punto del color activo ----
        FrameLayout cw = new FrameLayout(ctx);
        cw.setLayoutParams(new LinearLayout.LayoutParams(UiKit.dp(ctx, 46), UiKit.dp(ctx, 46)));
        cw.setForeground(UiKit.rippleBorderless(ctx));
        ImageButton colorIcon = UiKit.iconButton(ctx, R.drawable.ic_color, 46);
        colorIcon.setLayoutParams(new FrameLayout.LayoutParams(
                UiKit.dp(ctx, 46), UiKit.dp(ctx, 46), Gravity.CENTER));
        colorIcon.setClickable(false);
        colorIcon.setFocusable(false);
        cw.addView(colorIcon);
        colorDotDraw = new GradientDrawable();
        colorDotDraw.setShape(GradientDrawable.OVAL);
        View dot = new View(ctx);
        dot.setBackground(colorDotDraw);
        FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(
                UiKit.dp(ctx, 10), UiKit.dp(ctx, 10), Gravity.CENTER);
        dot.setLayoutParams(dlp);
        cw.addView(dot);
        colorWrap = cw;
        colorDot = dot;
        dock.addView(cw);
        dockViews[5] = cw;

        // ---- tamano + texturas ----
        btnSize = UiKit.iconButton(ctx, R.drawable.ic_size, 46);
        dock.addView(btnSize);
        dockViews[6] = btnSize;

        dock.addView(divider());
        dock.addView(spacer());

        // ---- historial ----
        btnUndo = UiKit.iconButton(ctx, R.drawable.ic_undo, 46);
        btnRedo = UiKit.iconButton(ctx, R.drawable.ic_redo, 46);
        dock.addView(btnUndo);
        dock.addView(btnRedo);
        dockViews[7] = btnUndo;
        dockViews[8] = btnRedo;

        // ---- fondo de la nota ----
        btnBackground = UiKit.iconButton(ctx, R.drawable.ic_background, 46);
        dock.addView(btnBackground);
        dockViews[9] = btnBackground;

        // El toque ejecuta la accion asignada; la pulsacion larga permite
        // reasignarla (se guarda y el icono se actualiza al momento).
        for (int i = 0; i < DOCK_SLOTS; i++) bindDockSlot(i);
        for (int i = 0; i < DOCK_SLOTS; i++) applyDockIcon(i, dockActions[i]);

        config.addListener(this);
        applyColors();
        refresh();
    }

    private void bindDockSlot(final int slot) {
        View v = dockViews[slot];
        if (v == null) return;
        v.setOnClickListener(x -> performAction(dockActions[slot]));
        v.setOnLongClickListener(x -> {
            showDockActionPicker(slot);
            return true;
        });
    }

    /** Ejecuta una accion configurable (PenConfig.ACTION_*). */
    public void performAction(int action) {
        switch (action) {
            case PenConfig.ACTION_UNDO: strokes.undo(); break;
            case PenConfig.ACTION_REDO: strokes.redo(); break;
            case PenConfig.ACTION_PEN: config.setTool(PenConfig.TOOL_PEN); break;
            case PenConfig.ACTION_ERASER:
                config.setTool(config.getTool() == PenConfig.TOOL_ERASER
                        ? PenConfig.TOOL_PEN : PenConfig.TOOL_ERASER);
                break;
            case PenConfig.ACTION_LASSO:
                config.setTool(config.getTool() == PenConfig.TOOL_LASSO
                        ? PenConfig.TOOL_PEN : PenConfig.TOOL_LASSO);
                break;
            case PenConfig.ACTION_TEXT:
                config.setTool(config.getTool() == PenConfig.TOOL_TEXT
                        ? PenConfig.TOOL_PEN : PenConfig.TOOL_TEXT);
                break;
            case PenConfig.ACTION_SHAPE:
                config.setTool(PenConfig.TOOL_SHAPE);
                showShapePicker();
                break;
            case PenConfig.ACTION_COLOR: showColorDialog(); break;
            case PenConfig.ACTION_SIZE: showSizePopup(); break;
            case PenConfig.ACTION_BACKGROUND: actions.onBackground(); break;
            default: break;
        }
    }

    private void showDockActionPicker(final int slot) {
        final String[] names = new String[PenConfig.ACTION_COUNT];
        final int[] ids = new int[PenConfig.ACTION_COUNT];
        names[0] = ctx.getString(R.string.action_none);
        ids[0] = PenConfig.ACTION_NONE;
        int n = 1;
        String[] labels = actionLabels();
        int[] order = {
                PenConfig.ACTION_PEN, PenConfig.ACTION_ERASER, PenConfig.ACTION_LASSO,
                PenConfig.ACTION_TEXT, PenConfig.ACTION_SHAPE, PenConfig.ACTION_COLOR,
                PenConfig.ACTION_SIZE, PenConfig.ACTION_UNDO, PenConfig.ACTION_REDO,
                PenConfig.ACTION_BACKGROUND,
        };
        for (int i = 0; i < order.length; i++) {
            names[n] = labels[order[i]];
            ids[n] = order[i];
            n++;
        }
        int checked = 0;
        for (int i = 0; i < n; i++) if (ids[i] == dockActions[slot]) checked = i;
        final int[] choice = { checked };
        AlertDialog d = new AlertDialog.Builder(ctx)
                .setTitle(R.string.dock_action_title)
                .setSingleChoiceItems(names, checked, (dlg, which) -> {
                    choice[0] = which;
                })
                .setPositiveButton(R.string.done, (dlg, w) -> {
                    int a = ids[choice[0]];
                    dockActions[slot] = a;
                    AppSettings.get(ctx).setDockAction(slot, a);
                    applyDockIcon(slot, a);
                    refresh();
                })
                .setNegativeButton(R.string.cancel, null)
                .create();
        d.setOnShowListener(x -> {
            Window w = d.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(UiKit.roundRect(
                        UiKit.surfaceSolid(dark), UiKit.dp(ctx, 22)));
                UiKit.immersive(w);
            }
        });
        d.show();
    }

    private String[] actionLabels() {
        String[] a = new String[PenConfig.ACTION_COUNT];
        a[PenConfig.ACTION_NONE] = ctx.getString(R.string.action_none);
        a[PenConfig.ACTION_PEN] = ctx.getString(R.string.tool_pen);
        a[PenConfig.ACTION_ERASER] = ctx.getString(R.string.tool_eraser);
        a[PenConfig.ACTION_LASSO] = ctx.getString(R.string.tool_lasso);
        a[PenConfig.ACTION_TEXT] = ctx.getString(R.string.tool_text);
        a[PenConfig.ACTION_SHAPE] = ctx.getString(R.string.tool_shape);
        a[PenConfig.ACTION_COLOR] = ctx.getString(R.string.color);
        a[PenConfig.ACTION_SIZE] = ctx.getString(R.string.tool_size);
        a[PenConfig.ACTION_UNDO] = ctx.getString(R.string.undo);
        a[PenConfig.ACTION_REDO] = ctx.getString(R.string.redo);
        a[PenConfig.ACTION_BACKGROUND] = ctx.getString(R.string.paper_style);
        return a;
    }

    private int iconForAction(int action) {
        switch (action) {
            case PenConfig.ACTION_UNDO: return R.drawable.ic_undo;
            case PenConfig.ACTION_REDO: return R.drawable.ic_redo;
            case PenConfig.ACTION_ERASER: return R.drawable.ic_eraser;
            case PenConfig.ACTION_LASSO: return R.drawable.ic_lasso;
            case PenConfig.ACTION_TEXT: return R.drawable.ic_text;
            case PenConfig.ACTION_SHAPE: return R.drawable.ic_shape;
            case PenConfig.ACTION_COLOR: return R.drawable.ic_color;
            case PenConfig.ACTION_SIZE: return R.drawable.ic_size;
            case PenConfig.ACTION_BACKGROUND: return R.drawable.ic_background;
            case PenConfig.ACTION_NONE: return R.drawable.ic_close;
            case PenConfig.ACTION_PEN:
            default: return R.drawable.ic_pen;
        }
    }

    private void applyDockIcon(int slot, int action) {
        View v = dockViews[slot];
        if (v instanceof ImageButton) {
            ((ImageButton) v).setImageResource(iconForAction(action));
            UiKit.tint((ImageButton) v, UiKit.onSurface(dark));
        } else if (v instanceof FrameLayout) {
            FrameLayout f = (FrameLayout) v;
            if (f.getChildAt(0) instanceof ImageButton) {
                ((ImageButton) f.getChildAt(0)).setImageResource(iconForAction(action));
                UiKit.tint((ImageButton) f.getChildAt(0), UiKit.onSurface(dark));
            }
            if (f.getChildAt(1) != null) {
                f.getChildAt(1).setVisibility(action == PenConfig.ACTION_COLOR
                        ? View.VISIBLE : View.GONE);
            }
        }
    }

    private View divider() {
        View v = new View(ctx);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                Math.max(1, UiKit.dp(ctx, 0.7f)), UiKit.dp(ctx, 22));
        lp.setMargins(UiKit.dp(ctx, 3), 0, UiKit.dp(ctx, 3), 0);
        v.setLayoutParams(lp);
        v.setBackgroundColor(UiKit.outline(dark));
        return v;
    }

    private View spacer() {
        View v = new View(ctx);
        v.setLayoutParams(new LinearLayout.LayoutParams(UiKit.dp(ctx, 6), 1));
        return v;
    }

    // ---------------------------------------------------------------- color

    private void showColorDialog() {
        LinearLayout body = new LinearLayout(ctx);
        body.setOrientation(LinearLayout.VERTICAL);

        // los 5 principales, grandes
        LinearLayout main = new LinearLayout(ctx);
        main.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout[] holder = new LinearLayout[1];
        final AlertDialog[] dialogRef = new AlertDialog[1];
        for (int i = 0; i < 5; i++) {
            final int color = PenConfig.PALETTE[i];
            main.addView(colorDotView(color, 46, dialogRef), weightParams());
        }
        body.addView(main);

        TextView more = UiKit.text(ctx, ctx.getString(R.string.more_colors), 11.5f,
                UiKit.soft(dark), false);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = UiKit.dp(ctx, 16);
        mlp.bottomMargin = UiKit.dp(ctx, 8);
        body.addView(more, mlp);

        LinearLayout grid = new LinearLayout(ctx);
        grid.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 5; i < PenConfig.PALETTE_FULL.length; i++) {
            final int color = PenConfig.PALETTE_FULL[i];
            grid.addView(colorDotView(color, 34, dialogRef), weightParams());
        }
        body.addView(grid);

        AlertDialog dialog = new AlertDialog.Builder(ctx)
                .setTitle(R.string.color)
                .setView(body)
                .setNegativeButton(R.string.cancel, null)
                .create();
        dialogRef[0] = dialog;
        dialog.setOnShowListener(x -> {
            Window w = dialog.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(UiKit.roundRect(
                        UiKit.surfaceSolid(dark), UiKit.dp(ctx, 22)));
                UiKit.immersive(w); // sin barra de estado sobre el dialogo
            }
        });
        dialog.show();
    }

    /** Devuelve el contenedor tactil del circulo de color. */
    private View colorDotView(final int color, int sizeDp, final AlertDialog[] dialogRef) {
        FrameLayout wrap = new FrameLayout(ctx);
        View dot = new View(ctx);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        boolean selected = config.getColor() == color;
        d.setStroke(UiKit.dp(ctx, selected ? 3 : 1),
                selected ? UiKit.accent(dark) : UiKit.outline(dark));
        dot.setBackground(d);
        int s = UiKit.dp(ctx, sizeDp);
        wrap.addView(dot, new FrameLayout.LayoutParams(s, s, Gravity.CENTER));
        wrap.setOnClickListener(v -> {
            config.setColor(color);
            if (dialogRef[0] != null) dialogRef[0].dismiss();
        });
        return wrap;
    }

    private LinearLayout.LayoutParams weightParams() {
        return new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
    }

    // ---------------------------------------------------------------- tamano

    private void showSizePopup() {
        if (sizePopup != null && sizePopup.isShowing()) { sizePopup.dismiss(); return; }

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(UiKit.dp(ctx, 18), UiKit.dp(ctx, 16),
                UiKit.dp(ctx, 18), UiKit.dp(ctx, 14));
        card.setBackground(UiKit.roundRect(UiKit.surfaceSolid(dark), UiKit.dp(ctx, 20)));
        card.setElevation(UiKit.dp(ctx, 10));

        card.addView(UiKit.text(ctx, "Trazo", 12f, UiKit.soft(dark), false));

        // chips de textura
        LinearLayout chips = new LinearLayout(ctx);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        int[] labels = { R.string.tex_pen, R.string.tex_pencil,
                R.string.tex_marker, R.string.tex_highlight };
        for (int i = 0; i < 4; i++) {
            final int tex = i;
            TextView chip = UiKit.text(ctx, ctx.getString(labels[i]), 12.5f,
                    UiKit.onSurface(dark), false);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(UiKit.dp(ctx, 4), UiKit.dp(ctx, 8),
                    UiKit.dp(ctx, 4), UiKit.dp(ctx, 8));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMarginEnd(i < 3 ? UiKit.dp(ctx, 4) : 0);
            lp.topMargin = UiKit.dp(ctx, 8);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(v -> config.setTexture(tex));
            texChips[i] = chip;
            chips.addView(chip);
        }
        card.addView(chips);

        // vista previa del grosor
        FrameLayout previewWrap = new FrameLayout(ctx);
        previewWrap.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(ctx, 44)));
        widthPreview = new View(ctx);
        widthPreview.setLayoutParams(new FrameLayout.LayoutParams(
                UiKit.dp(ctx, 8), UiKit.dp(ctx, 8), Gravity.CENTER));
        previewWrap.addView(widthPreview);
        card.addView(previewWrap);

        widthBar = new SeekBar(ctx);
        widthBar.setMax(100);
        widthBar.setProgress(widthToProgress(config.getBaseWidthPx()));
        widthBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                if (!fromUser) return;
                config.setBaseWidthPx(progressToWidth(p));
                updateSizePreview();
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        card.addView(widthBar);

        // ---- borrador ----
        card.addView(UiKit.divider(ctx, UiKit.outline(dark)));
        final TextView eraserLabel = UiKit.text(ctx, eraserLabelText(),
                12f, UiKit.soft(dark), false);
        card.addView(eraserLabel);
        SeekBar eraserBar = new SeekBar(ctx);
        eraserBar.setMax(100);
        eraserBar.setProgress(eraserToProgress(config.getEraserRadiusPx()));
        eraserBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                if (!fromUser) return;
                float px = eraserProgressToPx(p);
                config.setEraserRadiusPx(px);
                AppSettings.get(ctx).setEraserRadiusDp(
                        px / ctx.getResources().getDisplayMetrics().density);
                eraserLabel.setText(eraserLabelText());
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        card.addView(eraserBar);

        sizePopup = new PopupWindow(card,
                UiKit.dp(ctx, 300), LinearLayout.LayoutParams.WRAP_CONTENT, true);
        sizePopup.setBackgroundDrawable(new ColorDrawable(0));
        sizePopup.setOutsideTouchable(true);
        sizePopup.setElevation(UiKit.dp(ctx, 8));
        sizePopup.setOnDismissListener(() -> sizePopup = null);

        // Justo encima de la barra flotante, centrado.
        sizePopup.showAtLocation(dock, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL,
                0, UiKit.dp(ctx, 76));

        refreshChips();
        updateSizePreview();
    }

    private void showShapePicker() {
        if (shapePopup != null && shapePopup.isShowing()) { shapePopup.dismiss(); return; }

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setPadding(UiKit.dp(ctx, 12), UiKit.dp(ctx, 10),
                UiKit.dp(ctx, 12), UiKit.dp(ctx, 10));
        card.setBackground(UiKit.roundRect(UiKit.surfaceSolid(dark), UiKit.dp(ctx, 20)));
        card.setElevation(UiKit.dp(ctx, 10));

        int[] labels = { R.string.shape_line, R.string.shape_rect,
                R.string.shape_ellipse, R.string.shape_triangle,
                R.string.shape_polyline, R.string.shape_curve };
        for (int i = 0; i < labels.length; i++) {
            final int kind = i;
            boolean sel = config.getShape() == kind;
            TextView chip = UiKit.text(ctx, ctx.getString(labels[i]), 12.5f,
                    sel ? UiKit.accent(dark) : UiKit.onSurface(dark), false);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(UiKit.dp(ctx, 8), UiKit.dp(ctx, 9),
                    UiKit.dp(ctx, 8), UiKit.dp(ctx, 9));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(i < labels.length - 1 ? UiKit.dp(ctx, 4) : 0);
            chip.setLayoutParams(lp);
            chip.setBackground(UiKit.roundRect(
                    sel ? UiKit.accentSoft(dark) : 0x00000000, UiKit.dp(ctx, 10)));
            chip.setOnClickListener(v -> {
                config.setShape(kind);
                if (shapePopup != null) shapePopup.dismiss();
            });
            card.addView(chip);
        }

        shapePopup = new PopupWindow(card,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT, true);
        shapePopup.setBackgroundDrawable(new ColorDrawable(0));
        shapePopup.setOutsideTouchable(true);
        shapePopup.setElevation(UiKit.dp(ctx, 8));
        shapePopup.setOnDismissListener(() -> shapePopup = null);
        shapePopup.showAtLocation(dock, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL,
                0, UiKit.dp(ctx, 76));
    }

    private void refreshChips() {
        if (texChips[0] == null) return;
        for (int i = 0; i < 4; i++) {
            boolean sel = config.getTexture() == i;
            texChips[i].setTextColor(sel ? UiKit.accent(dark) : UiKit.soft(dark));
            texChips[i].setBackground(UiKit.roundRect(
                    sel ? UiKit.accentSoft(dark) : 0x00000000, UiKit.dp(ctx, 10)));
        }
    }

    private void updateSizePreview() {
        if (widthPreview == null) return;
        int d = Math.max(UiKit.dp(ctx, 5),
                Math.round(config.getEffectiveWidthPx() / ctx.getResources()
                        .getDisplayMetrics().density * 2.2f));
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) widthPreview.getLayoutParams();
        lp.width = d;
        lp.height = d;
        widthPreview.setLayoutParams(lp);
        widthPreview.setBackground(UiKit.circle(config.getColor()));
    }

    private int widthToProgress(float px) {
        float dpv = px / ctx.getResources().getDisplayMetrics().density;
        return Math.max(0, Math.min(100, Math.round((dpv - 1.5f) / 10.5f * 100f)));
    }

    private float progressToWidth(int p) {
        return (1.5f + p / 100f * 10.5f) * ctx.getResources().getDisplayMetrics().density;
    }

    // Radio del borrador: 0 = automatico; 1..100 => 4..40 dp de radio.
    private int eraserToProgress(float px) {
        if (px <= 0f) return 0;
        float dpv = px / ctx.getResources().getDisplayMetrics().density;
        return Math.max(1, Math.min(100,
                Math.round((dpv - 4f) / 36f * 99f) + 1));
    }

    private float eraserProgressToPx(int p) {
        if (p <= 0) return 0f;
        return (4f + (p - 1) / 99f * 36f)
                * ctx.getResources().getDisplayMetrics().density;
    }

    private String eraserLabelText() {
        float px = config.getEraserRadiusPx();
        if (px <= 0f) return ctx.getString(R.string.eraser_size_auto);
        int dpv = Math.round(px / ctx.getResources().getDisplayMetrics().density);
        return ctx.getString(R.string.eraser_size_value, dpv);
    }

    // ---------------------------------------------------------------- estado

    private void applyColors() {
        int on = UiKit.onSurface(dark);
        int soft = UiKit.soft(dark);
        UiKit.tint(btnPen, on);
        UiKit.tint(btnEraser, on);
        UiKit.tint(btnLasso, on);
        UiKit.tint(btnText, on);
        UiKit.tint(btnShape, on);
        UiKit.tint(btnSize, on);
        UiKit.tint(btnBackground, on);
        UiKit.tint(btnUndo, soft);
        UiKit.tint(btnRedo, soft);
        // icono del boton de color (hijo del FrameLayout)
        if (colorWrap instanceof FrameLayout) {
            View child = ((FrameLayout) colorWrap).getChildAt(0);
            if (child instanceof ImageButton) UiKit.tint((ImageButton) child, on);
        }
        dock.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                UiKit.surfaceSolid(dark)));
    }

    public void setDark(boolean d) {
        if (dark == d) return;
        dark = d;
        // los divisores se recrean con el nuevo color
        for (int i = 0; i < dock.getChildCount(); i++) {
            View v = dock.getChildAt(i);
            if (v instanceof View && v.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) v.getLayoutParams();
                if (lp.width <= Math.max(1, UiKit.dp(ctx, 0.7f)) + 1
                        && lp.height == UiKit.dp(ctx, 22)) {
                    v.setBackgroundColor(UiKit.outline(dark));
                }
            }
        }
        applyColors();
        refresh();
    }

    public void setStrokes(StrokeList list) {
        strokes = list;
        refresh();
    }

    @Override
    public void onConfigChanged() {
        refresh();
    }

    public void refresh() {
        colorDotDraw.setColor(config.getColor());
        int tool = config.getTool();
        setToolActive(btnPen, dockActions[0] == PenConfig.ACTION_PEN
                && tool == PenConfig.TOOL_PEN);
        setToolActive(btnEraser, dockActions[1] == PenConfig.ACTION_ERASER
                && tool == PenConfig.TOOL_ERASER);
        setToolActive(btnLasso, dockActions[2] == PenConfig.ACTION_LASSO
                && tool == PenConfig.TOOL_LASSO);
        setToolActive(btnText, dockActions[3] == PenConfig.ACTION_TEXT
                && tool == PenConfig.TOOL_TEXT);
        setToolActive(btnShape, dockActions[4] == PenConfig.ACTION_SHAPE
                && tool == PenConfig.TOOL_SHAPE);

        // Cualquier boton reasignado a deshacer/rehacer refleja su estado.
        for (int i = 0; i < DOCK_SLOTS; i++) {
            View v = dockViews[i];
            if (v == null) continue;
            int a = dockActions[i];
            if (a == PenConfig.ACTION_UNDO || a == PenConfig.ACTION_REDO) {
                boolean can = a == PenConfig.ACTION_UNDO
                        ? strokes.canUndo() : strokes.canRedo();
                v.setEnabled(can);
                v.setAlpha(can ? 1f : 0.3f);
            } else {
                v.setEnabled(true);
                v.setAlpha(1f);
            }
        }

        if (widthBar != null) widthBar.setProgress(widthToProgress(config.getBaseWidthPx()));
        updateSizePreview();
        refreshChips();
    }

    private void setToolActive(ImageButton b, boolean on) {
        b.setBackground(on ? UiKit.circle(UiKit.accentSoft(dark)) : null);
        UiKit.tint(b, on ? UiKit.accent(dark) : UiKit.onSurface(dark));
    }
}
