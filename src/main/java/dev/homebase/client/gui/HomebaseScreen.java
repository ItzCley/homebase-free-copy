package dev.homebase.client.gui;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.homebase.Protocol;
import dev.homebase.client.ClientPrefs;
import dev.homebase.client.HomebaseClient;
import dev.homebase.feature.*;
import dev.homebase.feature.Feature.Setting;
import dev.homebase.net.Payloads;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.gui.Click;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.text.Text;

import java.util.*;

/**
 * Homebase control center. Geometry/colors measured from the reference footage (panel ~1.9:1, sidebar ~22%,
 * row pitch ~9% of panel height, Roboto type, indigo selected pill with purple bar, color item icons, count badges).
 */
public class HomebaseScreen extends Screen {
    private static final int BG = 0xFF0B0D14, SIDEBAR = 0xFF0E1017, DIVIDER = 0xFF171A24, ROW = 0xFF10131C, ROW_HOVER = 0xFF161A26,
            TILE = 0xFF191C28, SEARCH = 0xFF12151E, SEARCH_BORDER = 0xFF1E2230, PILL = 0xFF1C1A44, BAR = 0xFF7C5CFF, ACCENT = 0xFF6D4AFF,
            TEXT = 0xFFF2F4F8, MUTED = 0xFF7E8394, BADGE = 0xFF1A1D27, BADGE_TEXT = 0xFF9AA0B0, OFF = 0xFF2B2F3D, TOOLTIP_BG = 0xFF1B0B33, TOOLTIP_EDGE = 0xFF7C5CFF;
    private static final int W = 460, H = 240, SIDE = 102, LIST_TOP = 58, FOOT = 22, ROW_H = 22;

    private enum Filter { ALL("All"), ON("On"), OFF("Off"), STARRED("Starred"); final String label; Filter(String l) { label = l; } }

    private static final Map<Category, Item> CAT_ICON = new EnumMap<>(Category.class);
    private static final Map<String, Item> FEATURE_ICON = new HashMap<>();
    static {
        CAT_ICON.put(Category.HOME, Items.OAK_DOOR); CAT_ICON.put(Category.COMBAT, Items.GOLDEN_HELMET);
        CAT_ICON.put(Category.ITEMS, Items.CHEST_MINECART); CAT_ICON.put(Category.WORLD, Items.GRASS_BLOCK);
        CAT_ICON.put(Category.PLAYERS, Items.LEVER); CAT_ICON.put(Category.STAFF, Items.PLAYER_HEAD);
        CAT_ICON.put(Category.PLUGINS, Items.BLAZE_ROD);
        FEATURE_ICON.put("combat_log", Items.DIAMOND_SWORD); FEATURE_ICON.put("attribute_swaps", Items.NETHERITE_SWORD);
        FEATURE_ICON.put("item_limits", Items.HOPPER); FEATURE_ICON.put("damage_limits", Items.SHIELD);
        FEATURE_ICON.put("damage_multipliers", Items.GOLDEN_APPLE); FEATURE_ICON.put("tnt_minecart_ban", Items.TNT_MINECART);
        FEATURE_ICON.put("no_explosion_block_damage", Items.TNT); FEATURE_ICON.put("announce", Items.BELL);
        FEATURE_ICON.put("anti_admin_abuse", Items.COMMAND_BLOCK); FEATURE_ICON.put("anti_ping_spoofing", Items.REPEATER);
        FEATURE_ICON.put("anti_spam", Items.WRITABLE_BOOK); FEATURE_ICON.put("anti_swear", Items.BARRIER);
        FEATURE_ICON.put("anti_vpn", Items.ENDER_EYE); FEATURE_ICON.put("anti_water_bucket_glitch", Items.WATER_BUCKET);
        FEATURE_ICON.put("afk_protection", Items.CLOCK); FEATURE_ICON.put("back", Items.COMPASS);
        FEATURE_ICON.put("chat_mentions", Items.NAME_TAG); FEATURE_ICON.put("discord", Items.PAPER);
        FEATURE_ICON.put("unstable_smp", Items.FISHING_ROD); FEATURE_ICON.put("strength_smp", Items.NETHERITE_SWORD);
    }

    private final long openedAt = System.currentTimeMillis();
    private final Map<String, Float> knob = new HashMap<>();
    private final Map<String, Double> pending = new HashMap<>();

    private int x0, y0;
    private TextFieldWidget search;
    private Category category = Category.HOME;
    private Filter filter = Filter.ALL;
    private String query = "";
    private int page = 0;
    private Feature settingsOf = null;
    private String dragging = null;

    public HomebaseScreen() { super(Text.literal("Homebase")); }

    @Override
    protected void init() {
        x0 = (width - W) / 2; y0 = (height - H) / 2;
        search = new TextFieldWidget(textRenderer, x0 + SIDE + 28, y0 + 40, W - SIDE - 70, 12, Text.literal("Search features"));
        search.setDrawsBackground(false);
        search.setPlaceholder(UiFont.t("Search features"));
        search.setText(query);
        search.setChangedListener(s -> { query = s; page = 0; });
        addDrawableChild(search);
    }
    @Override public boolean shouldPause() { return false; }
    @Override public void renderBackground(DrawContext ctx, int mx, int my, float delta) { }

    // ---------- state ----------
    private JsonObject cfg() {
        try { return JsonParser.parseString(HomebaseClient.configJson).getAsJsonObject(); } catch (RuntimeException e) { return new JsonObject(); }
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
    private int listTop() { return y0 + LIST_TOP; }
    private int perPage() { return (H - LIST_TOP - FOOT - 4) / ROW_H; }
    private int pages(int n) { return Math.max(1, (n + perPage() - 1) / perPage()); }

    // ---------- drawing helpers ----------
    private static void rr(DrawContext c, int x, int y, int w, int h, int r, int color) {
        c.fill(x, y + r, x + w, y + h - r, color);
        for (int i = 0; i < r; i++) {
            double dy = r - i - 0.5;
            int inset = (int) Math.round(r - Math.sqrt(r * r - dy * dy));
            c.fill(x + inset, y + i, x + w - inset, y + i + 1, color);
            c.fill(x + inset, y + h - 1 - i, x + w - inset, y + h - i, color);
        }
    }
    private void text(DrawContext c, String s, int x, int y, int color, boolean bold) {
        c.drawText(textRenderer, bold ? UiFont.b(s) : UiFont.t(s), x, y, color, false);
    }
    private int tw(String s, boolean bold) { return textRenderer.getWidth(bold ? UiFont.b(s) : UiFont.t(s)); }
    private String fit(String s, int max, boolean bold) {
        if (tw(s, bold) <= max) return s;
        while (s.length() > 1 && tw(s + "…", bold) > max) s = s.substring(0, s.length() - 1);
        return s + "…";
    }
    private static int lerp(int a, int b, float t) {
        int r = (int) (((a >> 16) & 255) + (((b >> 16) & 255) - ((a >> 16) & 255)) * t);
        int g = (int) (((a >> 8) & 255) + (((b >> 8) & 255) - ((a >> 8) & 255)) * t);
        int bl = (int) ((a & 255) + ((b & 255) - (a & 255)) * t);
        return 0xFF000000 | r << 16 | g << 8 | bl;
    }
    private Item iconFor(Feature f) { return FEATURE_ICON.getOrDefault(f.id(), CAT_ICON.get(f.category())); }
    private static String fmt(double v) { return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v); }

    private void iconRow(DrawContext c, int x, int y, int w, Item icon, String name, String desc, boolean hover) {
        rr(c, x, y, w, ROW_H - 2, 3, hover ? ROW_HOVER : ROW);
        rr(c, x + 3, y + 2, 18, 18, 3, TILE);
        c.drawItem(new ItemStack(icon), x + 4, y + 3);
        text(c, name, x + 26, y + 3, TEXT, true);
        text(c, fit(desc, w - 120, false), x + 26, y + 12, MUTED, false);
    }

    // ---------- render ----------
    @Override
    public void render(DrawContext ctx, int mx, int my, float delta) {
        float t = Math.min(1f, (System.currentTimeMillis() - openedAt) / 160f);
        ctx.fill(0, 0, width, height, (int) (140 * t) << 24);

        rr(ctx, x0 - 1, y0 - 1, W + 2, H + 2, 7, DIVIDER);
        rr(ctx, x0, y0, W, H, 6, BG);
        ctx.fill(x0 + 6, y0, x0 + SIDE, y0 + H, SIDEBAR);
        for (int i = 0; i < 6; i++) { // round the sidebar's left corners to match the panel
            double dy = 6 - i - 0.5; int inset = (int) Math.round(6 - Math.sqrt(36 - dy * dy));
            ctx.fill(x0 + inset, y0 + i, x0 + 6, y0 + i + 1, SIDEBAR);
            ctx.fill(x0 + inset, y0 + H - 1 - i, x0 + 6, y0 + H - i, SIDEBAR);
        }
        ctx.fill(x0, y0 + 6, x0 + 6, y0 + H - 6, SIDEBAR);
        ctx.fill(x0 + SIDE, y0, x0 + SIDE + 1, y0 + H, DIVIDER);

        // logo + title
        ctx.fill(x0 + 12, y0 + 16, x0 + 14, y0 + 24, ACCENT); ctx.fill(x0 + 20, y0 + 16, x0 + 22, y0 + 24, ACCENT);
        ctx.fill(x0 + 14, y0 + 19, x0 + 20, y0 + 21, TEXT); ctx.fill(x0 + 14, y0 + 12, x0 + 20, y0 + 14, ACCENT);
        text(ctx, "Homebase", x0 + 28, y0 + 14, TEXT, true);

        int sy = y0 + 38;
        for (Category cat : Category.values()) {
            boolean sel = cat == category && settingsOf == null;
            if (sel) { rr(ctx, x0 + 6, sy, SIDE - 12, 18, 3, PILL); ctx.fill(x0 + 6, sy + 3, x0 + 8, sy + 15, BAR); }
            ctx.drawItem(new ItemStack(CAT_ICON.get(cat)), x0 + 12, sy + 1);
            text(ctx, cat.label, x0 + 32, sy + 5, sel ? TEXT : 0xFFB9BECC, sel);
            int n = cat == Category.HOME ? 0 : FeatureRegistry.in(cat).size();
            if (n > 0) {
                String ns = String.valueOf(n); int bw = tw(ns, false) + 8;
                rr(ctx, x0 + SIDE - 10 - bw, sy + 4, bw, 11, 5, BADGE);
                text(ctx, ns, x0 + SIDE - 10 - bw + 4, sy + 6, BADGE_TEXT, false);
            }
            sy += 20;
        }
        for (String locked : new String[]{"Bosses", "Structures"}) { text(ctx, locked, x0 + 32, sy + 5, 0xFF4A4F60, false); sy += 20; }

        // header
        List<Feature> list = visible();
        String title = settingsOf != null ? settingsOf.name() : !query.isBlank() ? "Search: " + query : category.label;
        text(ctx, title, x0 + SIDE + 12, y0 + 8, TEXT, true);
        if (settingsOf == null) {
            int total = FeatureRegistry.ALL.size(), on = (int) FeatureRegistry.ALL.stream().filter(this::enabled).count();
            String sub = !query.isBlank() ? list.size() + " features match"
                    : category == Category.HOME ? "Homebase " + "0.1.0" + " · " + on + " of " + total + " features on"
                    : list.size() + " features, " + list.stream().filter(this::enabled).count() + " switched on";
            text(ctx, sub, x0 + SIDE + 12, y0 + 22, MUTED, false);
        }
        text(ctx, "↻", x0 + W - 34, y0 + 9, MUTED, false);
        text(ctx, "✕", x0 + W - 18, y0 + 9, MUTED, false);
        rr(ctx, x0 + SIDE + 10, y0 + 36, W - SIDE - 22, 18, 4, SEARCH_BORDER);
        rr(ctx, x0 + SIDE + 11, y0 + 37, W - SIDE - 24, 16, 4, SEARCH);
        text(ctx, "⌕", x0 + SIDE + 18, y0 + 40, MUTED, false);

        Feature hover = null; int hoverY = 0;
        int rx = x0 + SIDE + 10, rw = W - SIDE - 22;
        if (!HomebaseClient.authorized) {
            text(ctx, "Not authorized. Owners only.", rx, listTop() + 6, 0xFFE05555, false);
        } else if (settingsOf != null) {
            renderSettings(ctx);
        } else {
            if (category == Category.HOME && query.isBlank()) {
                int y = listTop();
                iconRow(ctx, rx, y, rw, Items.DIAMOND, "Homebase 0.1.0", "Everything your server needs, all in one homebase.", false);
                iconRow(ctx, rx, y + ROW_H, rw, Items.NETHER_STAR, "Add favorites", "Star a feature from the list, or open one and star the settings you want.", false);
                if (list.isEmpty()) iconRow(ctx, rx, y + ROW_H * 2, rw, Items.IRON_INGOT, "No favorites yet", "Star the features and settings you use most: click the star beside a feature.", false);
            }
            int rowsTop = category == Category.HOME && query.isBlank() ? listTop() + ROW_H * (list.isEmpty() ? 3 : 2) : listTop();
            int first = page * perPage();
            int avail = (y0 + H - FOOT - 4 - rowsTop) / ROW_H;
            for (int i = 0; i < avail && first + i < list.size(); i++) {
                Feature f = list.get(first + i);
                int ry = rowsTop + i * ROW_H;
                boolean over = mx >= rx && mx < rx + rw && my >= ry && my < ry + ROW_H;
                if (over) { hover = f; hoverY = ry; }
                iconRow(ctx, rx, ry, rw - 70, iconFor(f), f.name(), f.description(), over);
                text(ctx, ClientPrefs.isFavorite(f.id()) ? "★" : "☆", rx + rw - 62, ry + 6, ClientPrefs.isFavorite(f.id()) ? 0xFFFFC53D : MUTED, false);
                if (!f.settings().isEmpty()) text(ctx, "⚙", rx + rw - 46, ry + 6, MUTED, false);
                float target = enabled(f) ? 1f : 0f;
                float k = knob.merge(f.id(), target, (cur, tgt) -> cur + (tgt - cur) * 0.35f);
                rr(ctx, rx + rw - 30, ry + 5, 24, 11, 5, lerp(OFF, ACCENT, k));
                int kx = rx + rw - 29 + Math.round(k * 13);
                rr(ctx, kx, ry + 6, 9, 9, 4, 0xFFFFFFFF);
            }
        }

        // footer
        int fy = y0 + H - FOOT + 5;
        if (settingsOf == null) {
            int fx = x0 + SIDE + 12;
            for (Filter fl : Filter.values()) {
                int w = tw(fl.label, false) + 12;
                if (fl == filter) rr(ctx, fx, fy - 3, w, 14, 5, ACCENT);
                text(ctx, fl.label, fx + 6, fy, fl == filter ? TEXT : MUTED, false);
                fx += w + 3;
            }
            String pg = "Page " + (page + 1) + " of " + pages(list.size());
            text(ctx, pg, x0 + W - 14 - tw(pg, false), fy, MUTED, false);
        }

        super.render(ctx, mx, my, delta);

        if (hover != null) {
            String tip = "Click: " + (hover.settings().isEmpty() ? "toggle" : "open settings");
            String body = fit(hover.description(), 220, false);
            int tw = Math.max(Math.max(tw(hover.name(), true), tw(tip, false)), tw(body, false)) + 12;
            int tx = Math.min(mx + 8, width - tw - 2), ty = Math.min(hoverY + ROW_H, height - 46);
            rr(ctx, tx - 1, ty - 1, tw + 2, 38, 4, TOOLTIP_EDGE);
            rr(ctx, tx, ty, tw, 36, 4, TOOLTIP_BG);
            text(ctx, hover.name(), tx + 6, ty + 4, TEXT, true);
            text(ctx, body, tx + 6, ty + 14, 0xFFB9BECC, false);
            text(ctx, tip, tx + 6, ty + 24, 0xFFC4A1FF, false);
        }
    }

    private void renderSettings(DrawContext ctx) {
        int x = x0 + SIDE + 12, w = W - SIDE - 24, y = listTop();
        text(ctx, fit(settingsOf.description(), w, false), x, y - 2, MUTED, false);
        y += 12;
        for (Setting s : settingsOf.settings()) {
            double v = settingValue(settingsOf, s);
            rr(ctx, x, y, 14, 16, 3, TILE); text(ctx, "▼", x + 3, y + 4, MUTED, false);
            rr(ctx, x + w - 14, y, 14, 16, 3, TILE); text(ctx, "▲", x + w - 11, y + 4, MUTED, false);
            int tx0 = x + 18, tx1 = x + w - 18;
            rr(ctx, tx0, y, tx1 - tx0, 16, 3, SEARCH);
            int kx = tx0 + (int) ((v - s.min()) / (s.max() - s.min()) * (tx1 - tx0 - 4));
            rr(ctx, kx, y, 4, 16, 2, ACCENT);
            String label = s.label() + ": " + fmt(v) + s.unit();
            text(ctx, label, (tx0 + tx1) / 2 - tw(label, true) / 2, y + 4, TEXT, true);
            y += 21;
        }
        int by = y0 + H - FOOT - 2;
        button(ctx, x, by, 96, "Reset to default", MUTED, OFF);
        button(ctx, x + w - 62, by, 62, "Save", TEXT, ACCENT);
        button(ctx, x + w - 122, by, 52, "Back", MUTED, OFF);
    }
    private void button(DrawContext ctx, int x, int y, int w, String label, int fg, int bg) {
        rr(ctx, x, y, w, 16, 4, bg);
        text(ctx, label, x + w / 2 - tw(label, true) / 2, y + 4, fg, true);
    }

    // ---------- input (1.21.9+ Click signatures; verify against your mappings) ----------
    @Override
    public boolean mouseClicked(Click click, boolean doubled) {
        if (super.mouseClicked(click, doubled)) return true;
        double mx = click.x(), my = click.y();
        if (click.button() != 0 || mx < x0 || mx > x0 + W || my < y0 || my > y0 + H) return false;

        if (my >= y0 + 4 && my < y0 + 20) {
            if (mx >= x0 + W - 22) { close(); return true; }
            if (mx >= x0 + W - 40 && mx < x0 + W - 24) {
                if (ClientPlayNetworking.canSend(Payloads.HandshakeC2S.ID)) ClientPlayNetworking.send(new Payloads.HandshakeC2S(Protocol.VERSION));
                return true;
            }
        }
        if (mx < x0 + SIDE) {
            int idx = (int) ((my - (y0 + 38)) / 20);
            if (idx >= 0 && idx < Category.values().length) { category = Category.values()[idx]; settingsOf = null; page = 0; search.setText(""); query = ""; }
            return true;
        }
        if (!HomebaseClient.authorized) return true;
        if (settingsOf != null) return clickSettings(mx, my);

        List<Feature> list = visible();
        if (my >= y0 + H - FOOT) {
            int fx = x0 + SIDE + 12;
            for (Filter fl : Filter.values()) {
                int w = tw(fl.label, false) + 12;
                if (mx >= fx && mx < fx + w) { filter = fl; page = 0; return true; }
                fx += w + 3;
            }
            if (mx > x0 + W - 90) page = (mx < x0 + W - 55) ? Math.max(0, page - 1) : Math.min(pages(list.size()) - 1, page + 1);
            return true;
        }
        int rx = x0 + SIDE + 10, rw = W - SIDE - 22;
        int rowsTop = category == Category.HOME && query.isBlank() ? listTop() + ROW_H * (list.isEmpty() ? 3 : 2) : listTop();
        int i = (int) ((my - rowsTop) / ROW_H);
        int idx = page * perPage() + i;
        if (my >= rowsTop && idx < list.size()) {
            Feature f = list.get(idx);
            if (mx >= rx + rw - 32) { send("features." + f.id(), String.valueOf(!enabled(f))); return true; }
            if (mx >= rx + rw - 64 && mx < rx + rw - 50) { ClientPrefs.toggleFavorite(f.id()); return true; }
            if (!f.settings().isEmpty()) { settingsOf = f; pending.clear(); } else send("features." + f.id(), String.valueOf(!enabled(f)));
        }
        return true;
    }

    private boolean clickSettings(double mx, double my) {
        int x = x0 + SIDE + 12, w = W - SIDE - 24, y = listTop() + 12;
        for (Setting s : settingsOf.settings()) {
            if (my >= y && my < y + 16) {
                if (mx >= x && mx < x + 14) { step(s, -1); return true; }
                if (mx >= x + w - 14) { step(s, +1); return true; }
                if (mx >= x + 18 && mx < x + w - 18) { dragging = s.key(); setFromMouse(s, mx); return true; }
            }
            y += 21;
        }
        int by = y0 + H - FOOT - 2;
        if (my >= by && my < by + 16) {
            if (mx >= x && mx < x + 96) { for (Setting s : settingsOf.settings()) pending.put(settingsOf.id() + "." + s.key(), s.def()); return true; }
            if (mx >= x + w - 122 && mx < x + w - 70) { settingsOf = null; pending.clear(); return true; }
            if (mx >= x + w - 62) {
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
        int tx0 = x0 + SIDE + 12 + 18, tx1 = x0 + W - 12 - 18;
        double f = Math.max(0, Math.min(1, (mx - tx0) / (double) (tx1 - tx0)));
        double v = s.min() + f * (s.max() - s.min());
        pending.put(settingsOf.id() + "." + s.key(), Math.max(s.min(), Math.min(s.max(), Math.round(v / s.step()) * s.step())));
    }
    @Override
    public boolean mouseDragged(Click click, double dx, double dy) {
        if (dragging != null && settingsOf != null)
            for (Setting s : settingsOf.settings()) if (s.key().equals(dragging)) { setFromMouse(s, click.x()); return true; }
        return super.mouseDragged(click, dx, dy);
    }
    @Override public boolean mouseReleased(Click click) { dragging = null; return super.mouseReleased(click); }
}
