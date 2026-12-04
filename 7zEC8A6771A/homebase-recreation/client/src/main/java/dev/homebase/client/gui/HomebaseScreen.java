package dev.homebase.client.gui;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.homebase.client.ClientPrefs;
import dev.homebase.client.HomebaseClient;
import dev.homebase.common.Protocol;
import dev.homebase.common.feature.*;
import dev.homebase.common.feature.Feature.Setting;
import dev.homebase.common.net.Payloads;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.Click;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;

import java.util.*;

/** Owner-only control center. Layout mirrors the reference: sidebar, header, search, feature rows, footer. */
public class HomebaseScreen extends Screen {
    // Palette sampled by eye from the reference frames (640x360 source, so approximate)
    private static final int BG = 0xFF0F0F14, SIDEBAR = 0xFF14141B, ROW_HOVER = 0xFF1B1B25, BORDER = 0xFF262633;
    private static final int TEXT = 0xFFE6E6EE, MUTED = 0xFF8A8A9C, ACCENT = 0xFF7C3AED, OFF = 0xFF3A3A48, TOOLTIP = 0xFF2A0E3A;
    private static final int W = 440, H = 270, SIDE = 96, HEAD = 44, FOOT = 24, ROW = 26;

    private enum Filter { ALL("All"), ON("On"), OFF("Off"), STARRED("Starred"); final String label; Filter(String l) { label = l; } }

    private final long openedAt = System.currentTimeMillis();
    private final Map<String, Float> knob = new HashMap<>();
    private final Map<String, Double> pending = new HashMap<>(); // unsaved slider values, key = featureId.key

    private int x0, y0;
    private TextFieldWidget search;
    private Category category = Category.HOME;
    private Filter filter = Filter.ALL;
    private String query = "";
    private int page = 0;
    private Feature settingsOf = null;
    private String dragging = null; // slider key being dragged

    public HomebaseScreen() { super(Text.literal("Homebase")); }

    @Override
    protected void init() {
        x0 = (width - W) / 2;
        y0 = (height - H) / 2;
        search = new TextFieldWidget(textRenderer, x0 + SIDE + 10, y0 + 22, W - SIDE - 60, 14, Text.literal("Search features"));
        search.setPlaceholder(Text.literal("Search features"));
        search.setText(query);
        search.setChangedListener(s -> { query = s; page = 0; });
        addDrawableChild(search);
    }

    @Override public boolean shouldPause() { return false; }
    @Override public void renderBackground(DrawContext ctx, int mx, int my, float delta) { /* custom dim drawn in render() */ }

    // ---------- state from server ----------
    private JsonObject cfg() {
        try { return JsonParser.parseString(HomebaseClient.configJson).getAsJsonObject(); }
        catch (RuntimeException e) { return new JsonObject(); }
    }
    private boolean enabled(Feature f) {
        JsonObject o = cfg();
        JsonElement e = o.has("features") ? o.getAsJsonObject("features").get(f.id()) : null;
        return e != null && e.isJsonPrimitive() && e.getAsBoolean();
    }
    private double settingValue(Feature f, Setting s) {
        Double p = pending.get(f.id() + "." + s.key());
        if (p != null) return p;
        JsonObject o = cfg();
        if (o.has("settings") && o.getAsJsonObject("settings").has(f.id())) {
            JsonObject fs = o.getAsJsonObject("settings").getAsJsonObject(f.id());
            if (fs.has(s.key())) return fs.get(s.key()).getAsDouble();
        }
        return s.def();
    }
    private void send(String path, String json) {
        if (ClientPlayNetworking.canSend(Payloads.ConfigUpdateC2S.ID)) ClientPlayNetworking.send(new Payloads.ConfigUpdateC2S(path, json));
    }

    // ---------- list model ----------
    private List<Feature> visible() {
        List<Feature> src = !query.isBlank() ? FeatureRegistry.ALL
                : category == Category.HOME ? FeatureRegistry.ALL.stream().filter(f -> ClientPrefs.isFavorite(f.id())).toList()
                : FeatureRegistry.in(category);
        String q = query.toLowerCase(Locale.ROOT);
        List<Feature> out = new ArrayList<>();
        for (Feature f : src) {
            if (!q.isBlank() && !f.name().toLowerCase(Locale.ROOT).contains(q) && !f.description().toLowerCase(Locale.ROOT).contains(q)) continue;
            switch (filter) {
                case ON -> { if (!enabled(f)) continue; }
                case OFF -> { if (enabled(f)) continue; }
                case STARRED -> { if (!ClientPrefs.isFavorite(f.id())) continue; }
                default -> {}
            }
            out.add(f);
        }
        return out;
    }
    private int listTop() { return y0 + HEAD + 4; }
    private int perPage() { return (H - HEAD - FOOT - 8) / ROW; }
    private int pages(int n) { return Math.max(1, (n + perPage() - 1) / perPage()); }

    // ---------- render ----------
    @Override
    public void render(DrawContext ctx, int mx, int my, float delta) {
        float t = Math.min(1f, (System.currentTimeMillis() - openedAt) / 140f);
        int dim = (int) (150 * t) << 24;
        ctx.fill(0, 0, width, height, dim);

        ctx.fill(x0 - 1, y0 - 1, x0 + W + 1, y0 + H + 1, BORDER);
        ctx.fill(x0, y0, x0 + W, y0 + H, BG);
        ctx.fill(x0, y0, x0 + SIDE, y0 + H, SIDEBAR);
        ctx.drawText(textRenderer, "Homebase", x0 + 20, y0 + 8, TEXT, false);
        ctx.fill(x0 + 8, y0 + 8, x0 + 16, y0 + 16, ACCENT);

        // Sidebar
        int sy = y0 + HEAD;
        for (Category c : Category.values()) {
            boolean sel = c == category && settingsOf == null;
            if (sel) ctx.fill(x0 + 4, sy, x0 + SIDE - 4, sy + 18, ACCENT & 0x55FFFFFF | 0x55000000);
            ctx.drawText(textRenderer, c.label, x0 + 12, sy + 5, sel ? TEXT : MUTED, false);
            int n = c == Category.HOME ? 0 : FeatureRegistry.in(c).size();
            if (n > 0) ctx.drawText(textRenderer, String.valueOf(n), x0 + SIDE - 14 - textRenderer.getWidth(String.valueOf(n)) + 8, sy + 5, MUTED, false);
            sy += 20;
        }
        for (String locked : new String[]{"Bosses", "Structures"}) { // visible but locked in the reference
            ctx.drawText(textRenderer, locked, x0 + 12, sy + 5, 0xFF4A4A58, false);
            sy += 20;
        }

        // Header
        List<Feature> list = visible();
        boolean auth = HomebaseClient.authorized;
        String title = settingsOf != null ? settingsOf.name() : !query.isBlank() ? "Search: " + query : category.label;
        ctx.drawText(textRenderer, title, x0 + SIDE + 10, y0 + 8, TEXT, false);
        ctx.drawText(textRenderer, "↻", x0 + W - 36, y0 + 24, MUTED, false);
        ctx.drawText(textRenderer, "✕", x0 + W - 18, y0 + 24, MUTED, false);
        int total = FeatureRegistry.ALL.size(), on = (int) FeatureRegistry.ALL.stream().filter(this::enabled).count();
        if (settingsOf == null) {
            String sub = !query.isBlank() ? list.size() + " features match" : category == Category.HOME
                    ? "Homebase " + "0.1.0" + " · " + on + " of " + total + " features on"
                    : list.size() + " features, " + list.stream().filter(this::enabled).count() + " switched on";
            ctx.drawText(textRenderer, sub, x0 + SIDE + 10 + textRenderer.getWidth(title) + 8, y0 + 8, MUTED, false);
        }

        Feature hover = null;
        int hoverY = 0;
        if (!auth) {
            ctx.drawText(textRenderer, "Not authorized. Ask the server console to run: homebase owner add <you>", x0 + SIDE + 10, listTop() + 8, 0xFFE05555, false);
        } else if (settingsOf != null) {
            renderSettings(ctx, mx, my);
        } else {
            int first = page * perPage();
            if (list.isEmpty()) {
                String empty = category == Category.HOME && query.isBlank() ? "No favorites yet. Star a feature to pin it here." : "Nothing here.";
                ctx.drawText(textRenderer, empty, x0 + SIDE + 10, listTop() + 8, MUTED, false);
            }
            for (int i = 0; i < perPage() && first + i < list.size(); i++) {
                Feature f = list.get(first + i);
                int ry = listTop() + i * ROW;
                boolean over = mx >= x0 + SIDE && mx < x0 + W && my >= ry && my < ry + ROW;
                if (over) { ctx.fill(x0 + SIDE + 4, ry, x0 + W - 4, ry + ROW - 2, ROW_HOVER); hover = f; hoverY = ry; }
                ctx.fill(x0 + SIDE + 10, ry + 5, x0 + SIDE + 20, ry + 15, ACCENT);
                ctx.drawText(textRenderer, f.name(), x0 + SIDE + 26, ry + 4, TEXT, false);
                ctx.drawText(textRenderer, textRenderer.trimToWidth(f.description(), W - SIDE - 150), x0 + SIDE + 26, ry + 14, MUTED, false);
                // star, gear, toggle
                ctx.drawText(textRenderer, ClientPrefs.isFavorite(f.id()) ? "★" : "☆", x0 + W - 74, ry + 8, ClientPrefs.isFavorite(f.id()) ? 0xFFFFC53D : MUTED, false);
                if (!f.settings().isEmpty()) ctx.drawText(textRenderer, "⚙", x0 + W - 58, ry + 8, MUTED, false);
                float target = enabled(f) ? 1f : 0f;
                float k = knob.merge(f.id(), target, (cur, tgt) -> cur + (tgt - cur) * 0.35f);
                ctx.fill(x0 + W - 40, ry + 8, x0 + W - 16, ry + 18, lerp(OFF, ACCENT, k));
                int kx = x0 + W - 39 + Math.round(k * 14);
                ctx.fill(kx, ry + 9, kx + 9, ry + 17, 0xFFFFFFFF);
            }
        }

        // Footer
        int fy = y0 + H - FOOT + 6;
        if (settingsOf == null) {
            int fx = x0 + SIDE + 10;
            for (Filter fl : Filter.values()) {
                int w = textRenderer.getWidth(fl.label) + 10;
                if (fl == filter) ctx.fill(fx, fy - 3, fx + w, fy + 11, ACCENT);
                ctx.drawText(textRenderer, fl.label, fx + 5, fy, fl == filter ? TEXT : MUTED, false);
                fx += w + 4;
            }
            String pg = "Page " + (page + 1) + " of " + pages(list.size());
            ctx.drawText(textRenderer, "‹ " + pg + " ›", x0 + W - 14 - textRenderer.getWidth("‹ " + pg + " ›"), fy, MUTED, false);
        }

        super.render(ctx, mx, my, delta); // search field

        if (hover != null) {
            String tip = "Click: " + (hover.settings().isEmpty() ? "toggle" : "open settings");
            int tw = Math.max(textRenderer.getWidth(hover.name()), textRenderer.getWidth(tip)) + 10;
            int tx = Math.min(mx + 8, width - tw - 2), ty = hoverY + ROW;
            ctx.fill(tx, ty, tx + tw, ty + 24, TOOLTIP);
            ctx.drawText(textRenderer, hover.name(), tx + 5, ty + 3, TEXT, false);
            ctx.drawText(textRenderer, tip, tx + 5, ty + 13, 0xFFC4A1FF, false);
        }
    }

    private void renderSettings(DrawContext ctx, int mx, int my) {
        int x = x0 + SIDE + 10, w = W - SIDE - 20, y = listTop();
        for (Setting s : settingsOf.settings()) {
            double v = settingValue(settingsOf, s);
            ctx.drawText(textRenderer, "▼", x, y + 6, MUTED, false);
            ctx.drawText(textRenderer, "▲", x + w - 8, y + 6, MUTED, false);
            int tx0 = x + 14, tx1 = x + w - 16;
            ctx.fill(tx0, y + 3, tx1, y + 18, 0xFF1A1A23);
            int kx = tx0 + (int) ((v - s.min()) / (s.max() - s.min()) * (tx1 - tx0 - 4));
            ctx.fill(kx, y + 3, kx + 4, y + 18, ACCENT);
            String label = s.label() + ": " + fmt(v) + s.unit();
            ctx.drawText(textRenderer, label, (tx0 + tx1) / 2 - textRenderer.getWidth(label) / 2, y + 7, TEXT, false);
            y += 22;
        }
        int by = y0 + H - FOOT - 4;
        button(ctx, x, by, 90, "Reset to default", MUTED, OFF);
        button(ctx, x + w - 60, by, 60, "Save", TEXT, ACCENT);
        button(ctx, x + w - 120, by, 50, "Back", MUTED, OFF);
    }
    private void button(DrawContext ctx, int x, int y, int w, String label, int fg, int bg) {
        ctx.fill(x, y, x + w, y + 16, bg);
        ctx.drawText(textRenderer, label, x + w / 2 - textRenderer.getWidth(label) / 2, y + 4, fg, false);
    }
    private static String fmt(double v) { return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v); }
    private static int lerp(int a, int b, float t) {
        int r = (int) (((a >> 16) & 255) + (((b >> 16) & 255) - ((a >> 16) & 255)) * t);
        int g = (int) (((a >> 8) & 255) + (((b >> 8) & 255) - ((a >> 8) & 255)) * t);
        int bl = (int) ((a & 255) + ((b & 255) - (a & 255)) * t);
        return 0xFF000000 | r << 16 | g << 8 | bl;
    }

    // ---------- input (1.21.9+ Click-based signatures; verify against your mappings) ----------
    @Override
    public boolean mouseClicked(Click click, boolean doubled) {
        if (super.mouseClicked(click, doubled)) return true;
        double mx = click.x(), my = click.y();
        if (click.button() != 0) return false;
        if (mx < x0 || mx > x0 + W || my < y0 || my > y0 + H) return false;

        if (my >= y0 + 22 && my < y0 + 36) {
            if (mx >= x0 + W - 20) { close(); return true; }
            if (mx >= x0 + W - 38 && mx < x0 + W - 22) { // refresh
                if (ClientPlayNetworking.canSend(Payloads.HandshakeC2S.ID)) ClientPlayNetworking.send(new Payloads.HandshakeC2S(Protocol.VERSION));
                return true;
            }
        }
        if (mx < x0 + SIDE) { // sidebar
            int idx = (int) ((my - (y0 + HEAD)) / 20);
            if (idx >= 0 && idx < Category.values().length) { category = Category.values()[idx]; settingsOf = null; page = 0; search.setText(""); query = ""; }
            return true;
        }
        if (!HomebaseClient.authorized) return true;
        if (settingsOf != null) return clickSettings(mx, my);

        List<Feature> list = visible();
        if (my >= y0 + H - FOOT) { // footer
            int fx = x0 + SIDE + 10;
            for (Filter fl : Filter.values()) {
                int w = textRenderer.getWidth(fl.label) + 10;
                if (mx >= fx && mx < fx + w) { filter = fl; page = 0; return true; }
                fx += w + 4;
            }
            if (mx > x0 + W - 80) { // pager
                int mid = x0 + W - 47;
                if (mx < mid) page = Math.max(0, page - 1); else page = Math.min(pages(list.size()) - 1, page + 1);
            }
            return true;
        }
        int i = (int) ((my - listTop()) / ROW);
        int idx = page * perPage() + i;
        if (my >= listTop() && i < perPage() && idx < list.size()) {
            Feature f = list.get(idx);
            if (mx >= x0 + W - 42) { send("features." + f.id(), String.valueOf(!enabled(f))); return true; }
            if (mx >= x0 + W - 76 && mx < x0 + W - 60) { ClientPrefs.toggleFavorite(f.id()); return true; }
            if (!f.settings().isEmpty()) { settingsOf = f; pending.clear(); }
            else send("features." + f.id(), String.valueOf(!enabled(f)));
        }
        return true;
    }

    private boolean clickSettings(double mx, double my) {
        int x = x0 + SIDE + 10, w = W - SIDE - 20, y = listTop();
        for (Setting s : settingsOf.settings()) {
            if (my >= y + 3 && my < y + 18) {
                if (mx >= x && mx < x + 12) { step(s, -1); return true; }
                if (mx >= x + w - 12) { step(s, +1); return true; }
                if (mx >= x + 14 && mx < x + w - 16) { dragging = s.key(); setFromMouse(s, mx); return true; }
            }
            y += 22;
        }
        int by = y0 + H - FOOT - 4;
        if (my >= by && my < by + 16) {
            if (mx >= x && mx < x + 90) { for (Setting s : settingsOf.settings()) pending.put(settingsOf.id() + "." + s.key(), s.def()); return true; }
            if (mx >= x + w - 120 && mx < x + w - 70) { settingsOf = null; pending.clear(); return true; }
            if (mx >= x + w - 60) {
                for (Map.Entry<String, Double> e : pending.entrySet()) send("settings." + e.getKey(), fmt(e.getValue()));
                pending.clear();
                return true;
            }
        }
        return true;
    }
    private void step(Setting s, int dir) {
        double v = settingValue(settingsOf, s) + dir * s.step();
        pending.put(settingsOf.id() + "." + s.key(), Math.max(s.min(), Math.min(s.max(), Math.round(v / s.step()) * s.step())));
    }
    private void setFromMouse(Setting s, double mx) {
        int tx0 = x0 + SIDE + 10 + 14, tx1 = x0 + W - 10 - 16;
        double f = Math.max(0, Math.min(1, (mx - tx0) / (double) (tx1 - tx0)));
        double v = s.min() + f * (s.max() - s.min());
        pending.put(settingsOf.id() + "." + s.key(), Math.max(s.min(), Math.min(s.max(), Math.round(v / s.step()) * s.step())));
    }

    @Override
    public boolean mouseDragged(Click click, double dx, double dy) {
        if (dragging != null && settingsOf != null) {
            for (Setting s : settingsOf.settings()) if (s.key().equals(dragging)) { setFromMouse(s, click.x()); return true; }
        }
        return super.mouseDragged(click, dx, dy);
    }
    @Override
    public boolean mouseReleased(Click click) { dragging = null; return super.mouseReleased(click); }
}
