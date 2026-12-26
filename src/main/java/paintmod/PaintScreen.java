package paintmod;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import org.lwjgl.glfw.GLFW;

import java.awt.Color;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BiConsumer;

public class PaintScreen extends Screen {
    private enum Tool {
        BRUSH("Кисть [B]"), ERASER("Ластик [E]"), FILL("Заливка [G]"), PICK("Пипетка [I]"),
        LINE("Линия [U]"), RECT("Прямоуг. [R]"), OVAL("Овал [O]"), LASSO("Лассо [L]"), HAND("Рука [H]");
        final String label;
        Tool(String label) { this.label = label; }
    }

    private record Hit(int x, int y, int w, int h, BiConsumer<Double, Double> action) {}

    private static final int LEFT = 78, RIGHT = 156, TOP = 20, BOTTOM = 14;
    private static final int[][] SIZES = {{384, 256}, {512, 512}, {64, 64}, {128, 128}};
    private static final int[] PALETTE = {
            0x000000, 0x444444, 0x888888, 0xCCCCCC, 0xFFFFFF, 0x7A3E1D, 0xB02E26, 0xFF0000,
            0xF9801D, 0xFFD83D, 0x80C71F, 0x1E7A1E, 0x169C9C, 0x3AB3DA, 0x0040FF, 0x3C44AA,
            0x8932B8, 0xC74EBD, 0xF38BAA, 0xFFCBA4};
    private static final ResourceLocation TEX = ResourceLocation.fromNamespaceAndPath("paintmod", "canvas");

    // всё это переживает закрытие меню
    private static Doc doc;
    private static Tool tool = Tool.BRUSH;
    private static float hue = 0, sat = 0, val = 0;
    private static int alpha = 255, size = 4, tolerance = 16, sizeIndex = 0;
    private static boolean soft, mirror, filled;
    private static final Deque<Integer> recent = new ArrayDeque<>();

    private final Screen parent;
    private final List<Hit> hits = new ArrayList<>();
    private Hit dragging;
    private DynamicTexture texture;
    private boolean dirty = true, placed, space, panning, drawing, moving, newArmed;
    private float ui = 1, zoom = 1, offX, offY;
    private int vw, vh;
    private double lastX, lastY, startX, startY;
    private int[] base, mask, floating;
    private boolean[] selection, startSelection;
    private final List<double[]> lasso = new ArrayList<>();
    private int moveX, moveY;
    private String hex, status = "";

    public PaintScreen(Screen parent) {
        super(Component.literal("Рисовалка"));
        this.parent = parent;
        if (doc == null) {
            doc = Doc.load(dir().resolve("autosave.bin"));
            if (doc == null) doc = new Doc(SIZES[0][0], SIZES[0][1]);
        }
    }

    private static Path dir() {
        return net.minecraft.client.Minecraft.getInstance().gameDirectory.toPath().resolve("paint");
    }

    @Override
    protected void init() {
        // интерфейс рисуется в своём масштабе, чтобы влезал при любом GUI Scale
        ui = Math.min(1f, Math.min(width / 640f, height / 360f));
        vw = (int) (width / ui);
        vh = (int) (height / ui);
        if (texture == null) makeTexture();
        if (!placed) fit();
    }

    private void makeTexture() {
        texture = new DynamicTexture(() -> "paintmod canvas", new NativeImage(doc.w, doc.h, true));
        minecraft.getTextureManager().register(TEX, texture);
        dirty = true;
    }

    private void fit() {
        zoom = Math.min((vw - LEFT - RIGHT - 16f) / doc.w, (vh - TOP - BOTTOM - 16f) / doc.h);
        offX = LEFT + (vw - LEFT - RIGHT - doc.w * zoom) / 2;
        offY = TOP + (vh - TOP - BOTTOM - doc.h * zoom) / 2;
        placed = true;
    }

    private int rgb() { return Color.HSBtoRGB(hue, sat, val) & 0xFFFFFF; }

    private void setRgb(int c) {
        float[] f = Color.RGBtoHSB((c >> 16) & 255, (c >> 8) & 255, c & 255, null);
        hue = f[0];
        sat = f[1];
        val = f[2];
    }

    // ---------- отрисовка ----------

    @Override
    public void renderBackground(GuiGraphics g, int mx, int my, float delta) {
        g.fill(0, 0, width, height, 0xFF1E1F22);
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float delta) {
        double mx = mouseX / ui, my = mouseY / ui;
        hits.clear();
        if (dirty) refresh();
        g.pose().pushMatrix();
        g.pose().scale(ui, ui);

        g.enableScissor(LEFT, TOP, vw - RIGHT, vh - BOTTOM);
        g.pose().pushMatrix();
        g.pose().translate(offX, offY);
        g.pose().scale(zoom, zoom);
        g.blit(RenderPipelines.GUI_TEXTURED, TEX, 0, 0, 0f, 0f, doc.w, doc.h, doc.w, doc.h);
        g.pose().popMatrix();
        for (int i = 0; i < lasso.size(); i++) {
            double[] a = lasso.get(i), b = lasso.get((i + 1) % lasso.size());
            int n = (int) Math.max(1, Math.hypot(b[0] - a[0], b[1] - a[1]) * zoom / 2);
            for (int k = 0; k < n; k++) {
                int x = (int) (offX + (a[0] + (b[0] - a[0]) * k / n + moveX) * zoom);
                int y = (int) (offY + (a[1] + (b[1] - a[1]) * k / n + moveY) * zoom);
                g.fill(x, y, x + 1, y + 1, k % 2 == 0 ? 0xFF000000 : 0xFFFFFFFF);
            }
        }
        if (onCanvasArea(mx, my) && (tool == Tool.BRUSH || tool == Tool.ERASER)) {
            for (int k = 0; k < 32; k++) {
                int x = (int) (mx + Math.cos(k * Math.PI / 16) * size * zoom / 2);
                int y = (int) (my + Math.sin(k * Math.PI / 16) * size * zoom / 2);
                g.fill(x, y, x + 1, y + 1, 0xFF808080);
            }
        }
        g.disableScissor();

        drawTopAndLeft(g);
        drawRight(g);
        g.drawString(font, "Холст " + doc.w + "x" + doc.h + "  зум " + Math.round(zoom * 100) + "%  " + status,
                LEFT + 4, vh - 11, 0xFFAAAAAA, false);
        g.pose().popMatrix();
    }

    private void button(GuiGraphics g, int x, int y, int w, String text, boolean on, Runnable run) {
        g.fill(x, y, x + w, y + 14, on ? 0xFF4C6EF5 : 0xFF3A3C42);
        g.drawString(font, text, x + (w - font.width(text)) / 2, y + 3, 0xFFFFFFFF, false);
        hits.add(new Hit(x, y, w, 14, (a, b) -> { if (dragging == null) run.run(); }));
    }

    private void slider(GuiGraphics g, int x, int y, int w, String label, int value, int max, BiConsumer<Integer, Void> set) {
        g.fill(x, y, x + w, y + 10, 0xFF33353A);
        g.fill(x, y, x + w * value / max, y + 10, 0xFF5C6370);
        g.drawString(font, label + " " + value, x + 3, y + 1, 0xFFFFFFFF, false);
        hits.add(new Hit(x, y, w, 10, (mx, my) ->
                set.accept((int) Math.round(Math.max(0, Math.min(1, (mx - x) / w)) * max), null)));
    }

    private void drawTopAndLeft(GuiGraphics g) {
        button(g, 4, 3, 54, "Отмена", false, () -> { doc.undo(); deselect(); });
        button(g, 60, 3, 54, "Вернуть", false, () -> { doc.redo(); deselect(); });
        button(g, 116, 3, 84, newArmed ? "Точно стереть?" : "Новый холст", newArmed, this::newCanvas);
        button(g, 202, 3, 72, "Сохр. PNG", false, this::export);
        button(g, 276, 3, 54, "Центр", false, this::fit);
        button(g, 332, 3, 60, "Зеркало", mirror, () -> mirror = !mirror);
        button(g, 394, 3, 54, "Закрыть", false, this::onClose);

        int y = TOP + 2;
        for (Tool t : Tool.values()) {
            button(g, 4, y, 70, t.label, tool == t, () -> tool = t);
            y += 16;
        }
        slider(g, 4, y + 4, 70, "Размер", size, 64, (v, n) -> size = Math.max(1, v));
        slider(g, 4, y + 16, 70, "Допуск", tolerance, 255, (v, n) -> tolerance = v);
        button(g, 4, y + 28, 70, "Мягкая", soft, () -> soft = !soft);
        button(g, 4, y + 44, 70, "Сплошные", filled, () -> filled = !filled);
    }

    private void drawRight(GuiGraphics g) {
        int x = vw - RIGHT + 4, w = 148, y = TOP + 2;
        // квадрат насыщенность/яркость + полоса оттенка
        for (int i = 0; i < w; i++) {
            g.fillGradient(x + i, y, x + i + 1, y + 96,
                    0xFF000000 | Color.HSBtoRGB(hue, i / (w - 1f), 1), 0xFF000000);
            g.fill(x + i, y + 102, x + i + 1, y + 118, 0xFF000000 | Color.HSBtoRGB(i / (float) w, 1, 1));
        }
        // пустая рамка-курсор: чёрная на светлом, белая на тёмном
        int cx = x + (int) (sat * (w - 1)), cy = y + (int) ((1 - val) * 95);
        int frame = val > 0.45f ? 0xFF000000 : 0xFFFFFFFF;
        g.fill(cx - 4, cy - 4, cx + 5, cy - 2, frame);
        g.fill(cx - 4, cy + 3, cx + 5, cy + 5, frame);
        g.fill(cx - 4, cy - 2, cx - 2, cy + 3, frame);
        g.fill(cx + 3, cy - 2, cx + 5, cy + 3, frame);
        // белый ползунок оттенка, выступает за полосу
        int hx = x + (int) (hue * (w - 1));
        g.fill(hx - 2, y + 99, hx + 3, y + 121, 0xFFFFFFFF);
        final int sy = y;
        hits.add(new Hit(x, y, w, 96, (mx, my) -> {
            sat = (float) Math.max(0, Math.min(1, (mx - x) / (w - 1)));
            val = 1 - (float) Math.max(0, Math.min(1, (my - sy) / 95));
        }));
        hits.add(new Hit(x, y + 99, w, 22, (mx, my) -> hue = (float) Math.max(0, Math.min(0.999, (mx - x) / w))));
        y += 124;

        int c = rgb();
        slider(g, x, y, w, "R", c >> 16, 255, (v, n) -> setRgb((rgb() & 0x00FFFF) | v << 16));
        slider(g, x, y + 11, w, "G", (c >> 8) & 255, 255, (v, n) -> setRgb((rgb() & 0xFF00FF) | v << 8));
        slider(g, x, y + 22, w, "B", c & 255, 255, (v, n) -> setRgb((rgb() & 0xFFFF00) | v));
        slider(g, x, y + 33, w, "A", alpha, 255, (v, n) -> alpha = v);
        y += 45;

        g.fill(x, y, x + 30, y + 14, 0xFF000000 | c);
        button(g, x + 34, y, w - 34, hex == null ? String.format("HEX #%06X", c) : "#" + hex + "_",
                hex != null, () -> hex = "");
        y += 17;

        for (int i = 0; i < PALETTE.length; i++) swatch(g, x + i % 10 * 15, y + i / 10 * 11, PALETTE[i]);
        int i = 0;
        for (int r : recent) swatch(g, x + i++ * 15, y + 24, r);
        y += 37;

        button(g, x, y, 23, "+", false, () -> addLayer(false));
        button(g, x + 25, y, 23, "x2", false, () -> addLayer(true));
        button(g, x + 50, y, 23, "Дел", false, () -> {
            if (doc.layers.size() < 2) return;
            doc.push();
            doc.layers.remove(doc.active);
            doc.active = Math.max(0, doc.active - 1);
            dirty = true;
        });
        button(g, x + 75, y, 23, "▲", false, () -> swap(1));
        button(g, x + 100, y, 23, "▼", false, () -> swap(-1));
        button(g, x + 125, y, 23, "⤓", false, () -> { doc.mergeDown(); dirty = true; });
        y += 16;
        slider(g, x, y, w, "Прозрачность слоя %", doc.layer().opacity, 100, (v, n) -> {
            doc.layer().opacity = v;
            dirty = true;
        });
        y += 12;

        int rows = Math.max(1, (vh - y - 2) / 13);
        int first = Math.max(0, doc.active - rows + 1);
        for (int k = doc.layers.size() - 1 - Math.max(0, doc.layers.size() - rows - first); k >= first; k--) {
            final int id = k, ly = y;
            Doc.Layer l = doc.layers.get(k);
            g.fill(x, ly, x + w, ly + 12, k == doc.active ? 0xFF4C6EF5 : 0xFF2B2D31);
            g.drawString(font, l.visible ? "●" : "○", x + 3, ly + 2, 0xFFFFFFFF, false);
            g.drawString(font, l.name, x + 16, ly + 2, 0xFFFFFFFF, false);
            hits.add(new Hit(x, ly, 14, 12, (a, b) -> {
                if (dragging == null) { l.visible = !l.visible; dirty = true; }
            }));
            hits.add(new Hit(x + 14, ly, w - 14, 12, (a, b) -> doc.active = id));
            y += 13;
        }
    }

    private void swatch(GuiGraphics g, int x, int y, int c) {
        g.fill(x, y, x + 13, y + 10, 0xFF000000 | c);
        hits.add(new Hit(x, y, 13, 10, (a, b) -> setRgb(c)));
    }

    private void refresh() {
        NativeImage img = texture.getPixels();
        for (int y = 0; y < doc.h; y++)
            for (int x = 0; x < doc.w; x++) {
                int checker = ((x / 8 + y / 8) % 2 == 0) ? 0xFFDDDDDD : 0xFFBBBBBB;
                int c = doc.composite(y * doc.w + x);
                img.setPixel(x, y, Doc.over(checker, c, c >>> 24));
            }
        texture.upload();
        dirty = false;
    }

    // ---------- действия ----------

    private void addLayer(boolean duplicate) {
        if (doc.layers.size() >= 20) return;
        doc.push();
        int[] px = duplicate ? doc.layer().px.clone() : new int[doc.w * doc.h];
        int n = 1;
        while (hasName("Слой " + n)) n++;
        doc.layers.add(++doc.active, new Doc.Layer("Слой " + n, px));
        dirty = true;
    }

    private boolean hasName(String s) { return doc.layers.stream().anyMatch(l -> l.name.equals(s)); }

    private void swap(int d) {
        int to = doc.active + d;
        if (to < 0 || to >= doc.layers.size()) return;
        doc.push();
        Collections.swap(doc.layers, doc.active, to);
        doc.active = to;
        dirty = true;
    }

    private void newCanvas() {
        if (!newArmed) {
            newArmed = true;
            status = "Следующий размер: " + SIZES[(sizeIndex + 1) % SIZES.length][0] + "px. Рисунок сотрётся";
            return;
        }
        export();
        sizeIndex = (sizeIndex + 1) % SIZES.length;
        doc = new Doc(SIZES[sizeIndex][0], SIZES[sizeIndex][1]);
        deselect();
        minecraft.getTextureManager().release(TEX);
        makeTexture();
        fit();
        newArmed = false;
    }

    private void export() {
        try (NativeImage img = new NativeImage(doc.w, doc.h, true)) {
            for (int y = 0; y < doc.h; y++)
                for (int x = 0; x < doc.w; x++) img.setPixel(x, y, doc.composite(y * doc.w + x));
            Files.createDirectories(dir());
            Path file = dir().resolve("art_" + System.currentTimeMillis() + ".png");
            img.writeToFile(file);
            status = "Сохранено: paint/" + file.getFileName();
        } catch (Exception e) {
            status = "Ошибка сохранения: " + e.getMessage();
        }
    }

    private void deselect() {
        selection = null;
        lasso.clear();
        dirty = true;
    }

    private void clearSelected(boolean fill) {
        if (selection == null) return;
        doc.push();
        int[] px = doc.layer().px.clone();
        for (int i = 0; i < px.length; i++)
            if (selection[i]) px[i] = fill ? Doc.over(px[i], rgb(), alpha) : 0;
        doc.layer().px = px;
        dirty = true;
    }

    private void remember() {
        int c = rgb();
        recent.remove(c);
        recent.addFirst(c);
        if (recent.size() > 10) recent.removeLast();
    }

    /** Мазок копится в маске, поэтому полупрозрачный цвет не темнеет внутри одного штриха. */
    private void stamp(double x, double y) {
        stampOne(x, y);
        if (mirror) stampOne(doc.w - x, y);
    }

    private void stampOne(double x, double y) {
        double cx = Math.floor(x) + 0.5, cy = Math.floor(y) + 0.5, r = size / 2.0;
        int[] px = doc.layer().px;
        for (int j = Math.max(0, (int) (cy - r)); j <= Math.min(doc.h - 1, (int) (cy + r)); j++)
            for (int i = Math.max(0, (int) (cx - r)); i <= Math.min(doc.w - 1, (int) (cx + r)); i++) {
                int p = j * doc.w + i;
                if (selection != null && !selection[p]) continue;
                double d = Math.hypot(i + 0.5 - cx, j + 0.5 - cy);
                if (d > r) continue;
                int cov = soft ? (int) (255 * (1 - d / (r + 0.5))) : 255;
                if (cov <= mask[p]) continue;
                mask[p] = cov;
                int a = cov * alpha / 255;
                px[p] = tool == Tool.ERASER
                        ? (base[p] & 0xFFFFFF) | ((base[p] >>> 24) * (255 - a) / 255) << 24
                        : Doc.over(base[p], rgb(), a);
                dirty = true;
            }
    }

    private void line(double x1, double y1, double x2, double y2) {
        int n = (int) Math.max(1, Math.ceil(Math.hypot(x2 - x1, y2 - y1)));
        for (int k = 0; k <= n; k++) stamp(x1 + (x2 - x1) * k / n, y1 + (y2 - y1) * k / n);
    }

    private void shape(double x, double y) {
        System.arraycopy(base, 0, doc.layer().px, 0, base.length);
        Arrays.fill(mask, 0);
        dirty = true;
        if (tool == Tool.LINE) line(startX, startY, x, y);
        else if (filled) {
            int keep = size;
            size = 1;
            double ax = (startX + x) / 2, ay = (startY + y) / 2;
            double rx = Math.abs(x - startX) / 2, ry = Math.abs(y - startY) / 2;
            for (double j = Math.floor(ay - ry) + 0.5; j <= ay + ry; j++)
                for (double i = Math.floor(ax - rx) + 0.5; i <= ax + rx; i++)
                    if (tool == Tool.RECT || Math.pow((i - ax) / rx, 2) + Math.pow((j - ay) / ry, 2) <= 1) stamp(i, j);
            size = keep;
        } else if (tool == Tool.RECT) {
            line(startX, startY, x, startY);
            line(x, startY, x, y);
            line(x, y, startX, y);
            line(startX, y, startX, startY);
        } else {
            double ax = (startX + x) / 2, ay = (startY + y) / 2, rx = (x - startX) / 2, ry = (y - startY) / 2;
            double px = ax + rx, py = ay;
            for (int k = 1; k <= 96; k++) {
                double nx = ax + rx * Math.cos(k * Math.PI / 48), ny = ay + ry * Math.sin(k * Math.PI / 48);
                line(px, py, nx, ny);
                px = nx;
                py = ny;
            }
        }
    }

    private void floodFill(int x, int y) {
        int start = y * doc.w + x;
        if (selection != null && !selection[start]) return;
        doc.push();
        int[] src = doc.layer().px, out = src.clone();
        boolean[] seen = new boolean[src.length];
        int[] stack = new int[src.length];
        int top = 0, target = src[start];
        stack[top++] = start;
        seen[start] = true;
        while (top > 0) {
            int p = stack[--top];
            out[p] = Doc.over(src[p], rgb(), alpha);
            int i = p % doc.w;
            int[] next = {i > 0 ? p - 1 : -1, i < doc.w - 1 ? p + 1 : -1, p - doc.w, p + doc.w};
            for (int n : next) {
                if (n < 0 || n >= src.length || seen[n] || (selection != null && !selection[n])) continue;
                if (!similar(src[n], target)) continue;
                seen[n] = true;
                stack[top++] = n;
            }
        }
        doc.layer().px = out;
        dirty = true;
    }

    private boolean similar(int a, int b) {
        for (int s = 0; s < 32; s += 8)
            if (Math.abs(((a >>> s) & 255) - ((b >>> s) & 255)) > tolerance) return false;
        return true;
    }

    private void buildSelection() {
        if (lasso.size() < 3) {
            deselect();
            return;
        }
        selection = new boolean[doc.w * doc.h];
        for (int y = 0; y < doc.h; y++) {
            List<Double> cross = new ArrayList<>();
            for (int i = 0; i < lasso.size(); i++) {
                double[] a = lasso.get(i), b = lasso.get((i + 1) % lasso.size());
                if ((a[1] > y + 0.5) != (b[1] > y + 0.5))
                    cross.add(a[0] + (y + 0.5 - a[1]) / (b[1] - a[1]) * (b[0] - a[0]));
            }
            Collections.sort(cross);
            for (int k = 0; k + 1 < cross.size(); k += 2)
                for (int x = Math.max(0, (int) Math.round(cross.get(k))); x < Math.min(doc.w, Math.round(cross.get(k + 1))); x++)
                    selection[y * doc.w + x] = true;
        }
    }

    private void moveSelection(int dx, int dy) {
        int[] out = base.clone();
        boolean[] moved = new boolean[out.length];
        for (int i = 0; i < out.length; i++) {
            if (!startSelection[i]) continue;
            int x = i % doc.w + dx, y = i / doc.w + dy;
            if (x < 0 || y < 0 || x >= doc.w || y >= doc.h) continue;
            int p = y * doc.w + x;
            out[p] = Doc.over(out[p], floating[i], floating[i] >>> 24);
            moved[p] = true;
        }
        doc.layer().px = out;
        selection = moved;
        dirty = true;
    }

    // ---------- мышь и клавиатура ----------

    private boolean onCanvasArea(double x, double y) {
        return x >= LEFT && x < vw - RIGHT && y >= TOP && y < vh - BOTTOM;
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent e, boolean doubled) {
        double mx = e.x() / ui, my = e.y() / ui;
        for (Hit h : hits) {
            if (mx >= h.x && mx < h.x + h.w && my >= h.y && my < h.y + h.h) {
                if (!(h.y == 3 && h.x == 116)) newArmed = false;
                hex = null;
                h.action.accept(mx, my);
                dragging = h;
                return true;
            }
        }
        if (!onCanvasArea(mx, my)) return true;
        hex = null;
        newArmed = false;
        lastX = mx;
        lastY = my;
        if (e.button() != 0 || space || tool == Tool.HAND) {
            panning = true;
            return true;
        }
        double x = (mx - offX) / zoom, y = (my - offY) / zoom;
        int ix = (int) Math.floor(x), iy = (int) Math.floor(y);
        boolean inside = ix >= 0 && iy >= 0 && ix < doc.w && iy < doc.h;
        boolean alt = (e.modifiers() & GLFW.GLFW_MOD_ALT) != 0;
        if (tool == Tool.PICK || alt) {
            if (inside) {
                int c = doc.composite(iy * doc.w + ix);
                if (c >>> 24 > 0) setRgb(c & 0xFFFFFF);
            }
            return true;
        }
        startX = x;
        startY = y;
        if (tool == Tool.LASSO) {
            if (selection != null && inside && selection[iy * doc.w + ix]) {
                doc.push();
                base = doc.layer().px.clone();
                floating = new int[base.length];
                startSelection = selection;
                for (int i = 0; i < base.length; i++)
                    if (selection[i]) {
                        floating[i] = base[i];
                        base[i] = 0;
                    }
                moving = true;
            } else {
                deselect();
                lasso.add(new double[]{x, y});
                drawing = true;
            }
            return true;
        }
        if (!doc.layer().visible) {
            status = "Слой скрыт";
            return true;
        }
        if (tool == Tool.FILL) {
            if (inside) {
                remember();
                floodFill(ix, iy);
            }
            return true;
        }
        doc.push();
        base = doc.layer().px.clone();
        doc.layer().px = base.clone();
        mask = new int[base.length];
        drawing = true;
        if (tool != Tool.ERASER) remember();
        if (tool == Tool.BRUSH || tool == Tool.ERASER) stamp(x, y);
        return true;
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent e, double dx, double dy) {
        double mx = e.x() / ui, my = e.y() / ui;
        if (dragging != null) {
            dragging.action.accept(mx, my);
            return true;
        }
        double x = (mx - offX) / zoom, y = (my - offY) / zoom;
        if (panning) {
            offX += (float) (mx - lastX);
            offY += (float) (my - lastY);
        } else if (moving) {
            moveX = (int) Math.round(x - startX);
            moveY = (int) Math.round(y - startY);
            moveSelection(moveX, moveY);
        } else if (drawing) {
            if (tool == Tool.LASSO) lasso.add(new double[]{x, y});
            else if (tool == Tool.BRUSH || tool == Tool.ERASER)
                line((lastX - offX) / zoom, (lastY - offY) / zoom, x, y);
            else shape(x, y);
        }
        lastX = mx;
        lastY = my;
        return true;
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent e) {
        if (drawing && tool == Tool.LASSO) buildSelection();
        if (moving) {
            for (double[] p : lasso) {
                p[0] += moveX;
                p[1] += moveY;
            }
            moveX = moveY = 0;
        }
        drawing = moving = panning = false;
        dragging = null;
        return true;
    }

    @Override
    public boolean mouseScrolled(double sx, double sy, double horizontal, double vertical) {
        double mx = sx / ui, my = sy / ui;
        if (drawing || moving || !onCanvasArea(mx, my)) return true;
        float next = (float) Math.max(0.2, Math.min(40, zoom * Math.pow(1.2, vertical)));
        offX = (float) (mx - (mx - offX) * next / zoom);
        offY = (float) (my - (my - offY) * next / zoom);
        zoom = next;
        return true;
    }

    @Override
    public boolean keyPressed(KeyEvent e) {
        int k = e.key();
        if (drawing || moving) return true;
        if (hex != null) {
            if (k == GLFW.GLFW_KEY_ESCAPE) hex = null;
            else if (k == GLFW.GLFW_KEY_BACKSPACE && !hex.isEmpty()) hex = hex.substring(0, hex.length() - 1);
            else if (k == GLFW.GLFW_KEY_ENTER && hex.length() == 6) {
                setRgb(Integer.parseInt(hex, 16));
                hex = null;
            }
            return true;
        }
        if ((e.modifiers() & (GLFW.GLFW_MOD_CONTROL | GLFW.GLFW_MOD_SUPER)) != 0) {
            if (k == GLFW.GLFW_KEY_Z) { doc.undo(); deselect(); }
            if (k == GLFW.GLFW_KEY_Y) { doc.redo(); deselect(); }
            if (k == GLFW.GLFW_KEY_S) export();
            if (k == GLFW.GLFW_KEY_D) deselect();
            return true;
        }
        switch (k) {
            case GLFW.GLFW_KEY_B -> tool = Tool.BRUSH;
            case GLFW.GLFW_KEY_E -> tool = Tool.ERASER;
            case GLFW.GLFW_KEY_G -> tool = Tool.FILL;
            case GLFW.GLFW_KEY_I -> tool = Tool.PICK;
            case GLFW.GLFW_KEY_U -> tool = Tool.LINE;
            case GLFW.GLFW_KEY_R -> tool = Tool.RECT;
            case GLFW.GLFW_KEY_O -> tool = Tool.OVAL;
            case GLFW.GLFW_KEY_L -> tool = Tool.LASSO;
            case GLFW.GLFW_KEY_H -> tool = Tool.HAND;
            case GLFW.GLFW_KEY_F -> clearSelected(true);
            case GLFW.GLFW_KEY_DELETE -> clearSelected(false);
            case GLFW.GLFW_KEY_LEFT_BRACKET -> size = Math.max(1, size - 1);
            case GLFW.GLFW_KEY_RIGHT_BRACKET -> size = Math.min(64, size + 1);
            case GLFW.GLFW_KEY_0 -> fit();
            case GLFW.GLFW_KEY_SPACE -> space = true;
            case GLFW.GLFW_KEY_ESCAPE -> onClose();
            default -> {}
        }
        return true;
    }

    @Override
    public boolean keyReleased(KeyEvent e) {
        if (e.key() == GLFW.GLFW_KEY_SPACE) space = false;
        return true;
    }

    @Override
    public boolean charTyped(CharacterEvent e) {
        char c = (char) e.codepoint();
        if (hex != null && hex.length() < 6 && Character.digit(c, 16) >= 0) hex += Character.toUpperCase(c);
        return true;
    }

    @Override
    public void onClose() {
        minecraft.setScreen(parent);
    }

    @Override
    public void removed() {
        doc.save(dir().resolve("autosave.bin"));
        minecraft.getTextureManager().release(TEX);
        texture = null;
        drawing = moving = panning = false;
    }

    @Override
    public boolean isPauseScreen() {
        return true;
    }
}
