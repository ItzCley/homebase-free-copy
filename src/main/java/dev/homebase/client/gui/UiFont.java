package dev.homebase.client.gui;

import net.minecraft.text.Style;
import net.minecraft.text.StyleSpriteSource;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

/** Custom UI font (Roboto, bundled). Isolated here: if the Style/font API differs in your mappings, fix only this file. */
public final class UiFont {
    private static final Style REG = Style.EMPTY.withFont(new StyleSpriteSource.Font(Identifier.of("homebase", "ui")));
    private static final Style BOLD = Style.EMPTY.withFont(new StyleSpriteSource.Font(Identifier.of("homebase", "ui_bold")));
    private UiFont() {}
    public static Text t(String s) { return Text.literal(s).setStyle(REG); }
    public static Text b(String s) { return Text.literal(s).setStyle(BOLD); }
}
