package paintmod;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Холст: слои, история, сохранение проекта. Цвета в формате ARGB. */
public class Doc {
    public static class Layer {
        String name;
        boolean visible = true;
        int opacity = 100;
        int[] px;
        Layer(String name, int[] px) { this.name = name; this.px = px; }
        // пиксели общие, перед изменением массив клонируется
        Layer copy() {
            Layer l = new Layer(name, px);
            l.visible = visible;
            l.opacity = opacity;
            return l;
        }
    }

    private record State(List<Layer> layers, int active) {}

    final int w, h;
    List<Layer> layers = new ArrayList<>();
    int active;
    private final Deque<State> undo = new ArrayDeque<>(), redo = new ArrayDeque<>();

    Doc(int w, int h) {
        this.w = w;
        this.h = h;
        int[] bg = new int[w * h];
        Arrays.fill(bg, 0xFFFFFFFF);
        layers.add(new Layer("Фон", bg));
        layers.add(new Layer("Слой 1", new int[w * h]));
        active = 1;
    }

    Layer layer() { return layers.get(active); }

    private State snapshot() { return new State(layers.stream().map(Layer::copy).toList(), active); }

    private void restore(State s) {
        layers = new ArrayList<>(s.layers().stream().map(Layer::copy).toList());
        active = s.active();
    }

    void push() {
        undo.push(snapshot());
        if (undo.size() > 40) undo.removeLast();
        redo.clear();
    }

    void undo() { if (!undo.isEmpty()) { redo.push(snapshot()); restore(undo.pop()); } }
    void redo() { if (!redo.isEmpty()) { undo.push(snapshot()); restore(redo.pop()); } }

    static int over(int dst, int rgb, int a) {
        if (a <= 0) return dst;
        int da = (dst >>> 24) * (255 - a) / 255;
        int oa = a + da;
        int r = (((rgb >> 16) & 255) * a + ((dst >> 16) & 255) * da) / oa;
        int g = (((rgb >> 8) & 255) * a + ((dst >> 8) & 255) * da) / oa;
        int b = ((rgb & 255) * a + (dst & 255) * da) / oa;
        return oa << 24 | r << 16 | g << 8 | b;
    }

    int composite(int i) {
        int c = 0;
        for (Layer l : layers)
            if (l.visible) c = over(c, l.px[i], (l.px[i] >>> 24) * l.opacity / 100);
        return c;
    }

    void mergeDown() {
        if (active == 0) return;
        push();
        Layer top = layers.get(active), low = layers.get(active - 1);
        int[] out = new int[w * h];
        for (int i = 0; i < out.length; i++) {
            int below = (low.px[i] & 0xFFFFFF) | ((low.px[i] >>> 24) * low.opacity / 100) << 24;
            out[i] = top.visible ? over(below, top.px[i], (top.px[i] >>> 24) * top.opacity / 100) : below;
        }
        low.px = out;
        low.opacity = 100;
        layers.remove(active--);
    }

    void save(Path file) {
        try {
            Files.createDirectories(file.getParent());
            try (DataOutputStream o = new DataOutputStream(new BufferedOutputStream(
                    new GZIPOutputStream(Files.newOutputStream(file))))) {
                o.writeInt(w);
                o.writeInt(h);
                o.writeInt(layers.size());
                for (Layer l : layers) {
                    o.writeUTF(l.name);
                    o.writeBoolean(l.visible);
                    o.writeInt(l.opacity);
                    for (int p : l.px) o.writeInt(p);
                }
            }
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    static Doc load(Path file) {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(
                new GZIPInputStream(Files.newInputStream(file))))) {
            Doc d = new Doc(in.readInt(), in.readInt());
            d.layers.clear();
            int n = in.readInt();
            for (int k = 0; k < n; k++) {
                Layer l = new Layer(in.readUTF(), new int[d.w * d.h]);
                l.visible = in.readBoolean();
                l.opacity = in.readInt();
                for (int i = 0; i < l.px.length; i++) l.px[i] = in.readInt();
                d.layers.add(l);
            }
            d.active = d.layers.size() - 1;
            return d;
        } catch (IOException e) {
            return null;
        }
    }
}
