package com.rafiq.ui;

import com.rafiq.core.Companion;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.text.Text;

/**
 * Floating actionbar-style voice bar above the hearts: live transcript +
 * thin pixel level meter. No box, no background, no frame.
 */
public final class VoiceHudOverlay {
    private static double smoothLevel;
    private static long lastActiveMs;
    private static String lastText = "";

    private VoiceHudOverlay() {}

    public static void render(DrawContext ctx, Companion companion) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null || client.currentScreen != null || client.options.hudHidden) return;
        String text = companion.currentInputLine().trim();
        boolean active = companion.micGateOpen() || !text.equals(lastText);
        if (!text.equals(lastText)) lastText = text;
        long now = System.currentTimeMillis();
        if (active) lastActiveMs = now;
        long since = now - lastActiveMs;
        if (since > 1500) { smoothLevel = 0; return; }
        float alpha = since <= 1200 ? 1f : 1f - (since - 1200) / 300f;
        int a = (int) (alpha * 255) << 24;

        int centerX = ctx.getScaledWindowWidth() / 2;
        int baseY = ctx.getScaledWindowHeight() - 52;
        if (client.player.getArmor() > 0 || client.player.getAir() < client.player.getMaxAir()) {
            baseY -= 10;
        }

        if (!text.isEmpty()) {
            String shown = text.length() > 60 ? "..." + text.substring(text.length() - 60) : text;
            String shaped = shapeArabic(shown);
            int textW = client.textRenderer.getWidth(shaped);
            int x = centerX - (textW + 10) / 2;
            // Tiny pixel mic icon, 6x8.
            int micColor = a | 0xFFFFFF;
            ctx.fill(x + 1, baseY - 11, x + 5, baseY - 6, micColor);
            ctx.fill(x, baseY - 6, x + 6, baseY - 5, micColor);
            ctx.fill(x + 2, baseY - 5, x + 4, baseY - 3, micColor);
            ctx.drawTextWithShadow(client.textRenderer, Text.literal(shaped),
                    x + 10, baseY - 12, a | 0xFFFFFF);
        }

        double target = Math.min(1.0, companion.micLevel() / 0.25);
        smoothLevel = smoothLevel * 0.65 + target * 0.35;
        int segments = 20;
        int segW = 4, gap = 1;
        int totalW = segments * segW + (segments - 1) * gap;
        int startX = centerX - totalW / 2;
        int lit = (int) Math.round(smoothLevel * segments);
        for (int i = 0; i < segments; i++) {
            int x = startX + i * (segW + gap);
            int color;
            if (i < lit) {
                int rgb = i < 12 ? 0x55FF55 : i < 17 ? 0xFFFF55 : 0xFF5555;
                color = a | rgb;
            } else {
                color = ((int) (alpha * 0x66) << 24);
            }
            ctx.fill(x, baseY, x + segW, baseY + 2, color);
        }
    }

    // Arabic presentation forms: isolated, final, initial, medial.
    private static final java.util.Map<Character, int[]> FORMS = new java.util.HashMap<>();
    private static final String RIGHT_JOINING = "\u0627\u0622\u0623\u0624\u0625\u0629\u062F\u0630\u0631\u0632\u0648\u0649\u0621";
    static {
        int[][] data = {
            {0x0621,0xFE80,0xFE80,0,0},{0x0622,0xFE81,0xFE82,0,0},{0x0623,0xFE83,0xFE84,0,0},
            {0x0624,0xFE85,0xFE86,0,0},{0x0625,0xFE87,0xFE88,0,0},
            {0x0626,0xFE89,0xFE8A,0xFE8B,0xFE8C},{0x0627,0xFE8D,0xFE8E,0,0},
            {0x0628,0xFE8F,0xFE90,0xFE91,0xFE92},{0x0629,0xFE93,0xFE94,0,0},
            {0x062A,0xFE95,0xFE96,0xFE97,0xFE98},{0x062B,0xFE99,0xFE9A,0xFE9B,0xFE9C},
            {0x062C,0xFE9D,0xFE9E,0xFE9F,0xFEA0},{0x062D,0xFEA1,0xFEA2,0xFEA3,0xFEA4},
            {0x062E,0xFEA5,0xFEA6,0xFEA7,0xFEA8},{0x062F,0xFEA9,0xFEAA,0,0},
            {0x0630,0xFEAB,0xFEAC,0,0},{0x0631,0xFEAD,0xFEAE,0,0},{0x0632,0xFEAF,0xFEB0,0,0},
            {0x0633,0xFEB1,0xFEB2,0xFEB3,0xFEB4},{0x0634,0xFEB5,0xFEB6,0xFEB7,0xFEB8},
            {0x0635,0xFEB9,0xFEBA,0xFEBB,0xFEBC},{0x0636,0xFEBD,0xFEBE,0xFEBF,0xFEC0},
            {0x0637,0xFEC1,0xFEC2,0xFEC3,0xFEC4},{0x0638,0xFEC5,0xFEC6,0xFEC7,0xFEC8},
            {0x0639,0xFEC9,0xFECA,0xFECB,0xFECC},{0x063A,0xFECD,0xFECE,0xFECF,0xFED0},
            {0x0641,0xFED1,0xFED2,0xFED3,0xFED4},{0x0642,0xFED5,0xFED6,0xFED7,0xFED8},
            {0x0643,0xFED9,0xFEDA,0xFEDB,0xFEDC},{0x0644,0xFEDD,0xFEDE,0xFEDF,0xFEE0},
            {0x0645,0xFEE1,0xFEE2,0xFEE3,0xFEE4},{0x0646,0xFEE5,0xFEE6,0xFEE7,0xFEE8},
            {0x0647,0xFEE9,0xFEEA,0xFEEB,0xFEEC},{0x0648,0xFEED,0xFEEE,0,0},
            {0x0649,0xFEEF,0xFEF0,0,0},{0x064A,0xFEF1,0xFEF2,0xFEF3,0xFEF4}
        };
        for (int[] row : data) FORMS.put((char) row[0], new int[]{row[1], row[2], row[3], row[4]});
    }

    private static boolean isArabic(char c) { return FORMS.containsKey(c); }
    private static boolean joinsForward(char c) {
        return isArabic(c) && RIGHT_JOINING.indexOf(c) < 0;
    }

    /**
     * Shape Arabic into connected presentation forms and put it in visual
     * (right-to-left) order, since Minecraft's font renderer does neither.
     */
    private static String shapeArabic(String text) {
        int n = text.length();
        char[] shaped = new char[n];
        for (int i = 0; i < n; i++) {
            char c = text.charAt(i);
            int[] forms = FORMS.get(c);
            if (forms == null) { shaped[i] = c; continue; }
            boolean prevJoins = i > 0 && joinsForward(text.charAt(i - 1));
            boolean nextJoins = i + 1 < n && isArabic(text.charAt(i + 1))
                    && text.charAt(i + 1) != '\u0621' && joinsForward(c);
            int form = prevJoins && nextJoins && forms[3] != 0 ? forms[3]
                    : prevJoins ? forms[1]
                    : nextJoins && forms[2] != 0 ? forms[2]
                    : forms[0];
            shaped[i] = (char) form;
        }
        // Minecraft's renderer already reverses RTL order; shaping only.
        return new String(shaped);
    }
}
