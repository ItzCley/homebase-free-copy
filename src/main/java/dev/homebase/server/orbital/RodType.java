package dev.homebase.server.orbital;

/** Custom fishing rods. Identity is stored in item data, so renaming in an anvil changes nothing. */
public enum RodType {
    NUKE("nuke", "Orbital Nuke Rod", 0xFF5555),
    STAB("stab", "Orbital Stab Rod", 0xFFAA00),
    WITHER("wither", "Wither Cannon Rod", 0xA06BFF),
    GRAPPLE("grapple", "Grappling Hook", 0x55E0FF);

    public final String id, display;
    public final int color;
    RodType(String id, String display, int color) { this.id = id; this.display = display; this.color = color; }
    public boolean isStrike() { return this != GRAPPLE; }
}
