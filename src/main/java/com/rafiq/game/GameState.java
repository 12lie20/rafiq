package com.rafiq.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.HostileEntity;
import net.minecraft.entity.passive.AnimalEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.biome.Biome;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Internal game data. This is context to help the companion understand the
 * situation - it is explicitly labelled as NOT visual evidence wherever it
 * is sent, so the model never claims to "see" something from data alone.
 */
public final class GameState {
    private GameState() {}

    public record Danger(String description, double distance) {}

    private static String facing(float yaw) {
        double deg = ((yaw % 360) + 360) % 360;
        String[] dirs = {"جنوب", "جنوب غرب", "غرب", "شمال غرب", "شمال", "شمال شرق", "شرق", "جنوب شرق"};
        return dirs[(int) Math.round(deg / 45.0) % 8];
    }

    private static String timeOfDay(long time) {
        long t = time % 24000;
        if (t < 1000) return "صباح بدري";
        if (t < 6000) return "نهار";
        if (t < 12000) return "عصر";
        if (t < 13800) return "غروب";
        if (t < 22000) return "ليل";
        return "آخر الليل";
    }

    /** Full snapshot as JSON for the get_game_state tool. Call on client thread. */
    /** Nearest hostiles described relative to the player's view direction. */
    public static String describeNearbyHostiles(double maxRange) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.world == null || mc.player == null) return "ما فيه بيانات";
        java.util.List<net.minecraft.entity.mob.HostileEntity> mobs = new java.util.ArrayList<>();
        for (net.minecraft.entity.Entity e : mc.world.getEntities()) {
            if (e instanceof net.minecraft.entity.mob.HostileEntity h && h.isAlive()
                    && h.getPos().distanceTo(mc.player.getPos()) <= maxRange) mobs.add(h);
        }
        mobs.sort(java.util.Comparator.comparingDouble(h -> h.getPos().distanceTo(mc.player.getPos())));
        if (mobs.isEmpty()) return "ما فيه وحوش قريبة ضمن " + (int) maxRange + " بلوك";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < Math.min(4, mobs.size()); i++) {
            net.minecraft.entity.mob.HostileEntity mob = mobs.get(i);
            double dx = mob.getX() - mc.player.getX();
            double dy = mob.getY() - mc.player.getY();
            double dz = mob.getZ() - mc.player.getZ();
            double dist = Math.hypot(dx, dz);
            double mobAngle = Math.toDegrees(Math.atan2(-dx, dz));
            double rel = ((mobAngle - mc.player.getYaw()) % 360 + 540) % 360 - 180;
            String dir = Math.abs(rel) <= 35 ? "قدامك"
                    : rel > 35 && rel <= 115 ? "يمينك"
                    : rel < -35 && rel >= -115 ? "يسارك" : "وراك";
            String vert = dy >= 2 ? " وفوقك بـ " + Math.round(dy) + " بلوك"
                    : dy <= -2 ? " وتحتك بـ " + Math.round(-dy) + " بلوك" : "";
            if (i > 0) out.append("؛ ");
            out.append(mob.getType().getName().getString())
               .append(" على بعد ").append(Math.round(dist)).append(" بلوك (")
               .append(dir).append(vert).append(")");
        }
        return out.toString();
    }

    public static JsonObject snapshot() {
        JsonObject out = new JsonObject();
        out.addProperty("_note", "بيانات لعبة داخلية للسياق فقط، ليست رؤية. لا تدّعِ أنك رأيت شيئاً اعتماداً عليها وحدها.");
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null || client.player == null || client.world == null) {
            out.addProperty("in_world", false);
            return out;
        }
        ClientPlayerEntity player = client.player;
        ClientWorld world = client.world;
        BlockPos pos = player.getBlockPos();

        out.addProperty("in_world", true);
        JsonObject position = new JsonObject();
        position.addProperty("x", pos.getX());
        position.addProperty("y", pos.getY());
        position.addProperty("z", pos.getZ());
        out.add("position", position);
        out.addProperty("facing", facing(player.getYaw()));
        out.addProperty("dimension", world.getRegistryKey().getValue().getPath());

        RegistryEntry<Biome> biome = world.getBiome(pos);
        biome.getKey().map(RegistryKey::getValue).ifPresent(id -> out.addProperty("biome", id.getPath()));

        out.addProperty("time", timeOfDay(world.getTimeOfDay()));
        out.addProperty("weather", world.isThundering() ? "عاصفة رعدية" : world.isRaining() ? "مطر" : "صافي");
        out.addProperty("health_out_of_20", Math.round(player.getHealth() * 10) / 10.0);
        out.addProperty("hunger_out_of_20", player.getHungerManager().getFoodLevel());
        out.addProperty("in_water", player.isTouchingWater());
        out.addProperty("on_fire", player.isOnFire());

        ItemStack hand = player.getMainHandStack();
        out.addProperty("holding", hand.isEmpty() ? "لا شيء" : hand.getName().getString());

        JsonArray inventory = new JsonArray();
        player.getInventory().main.stream()
                .filter(s -> !s.isEmpty())
                .limit(12)
                .forEach(s -> inventory.add(s.getName().getString() + " x" + s.getCount()));
        out.add("inventory_highlights", inventory);

        out.add("nearby_entities_internal_data", nearbyEntities(client, 32, 10));
        return out;
    }

    private static JsonArray nearbyEntities(MinecraftClient client, double radius, int limit) {
        JsonArray arr = new JsonArray();
        ClientPlayerEntity player = client.player;
        List<Entity> entities = new ArrayList<>();
        for (Entity e : client.world.getEntities()) {
            if (e == player) continue;
            if (e.distanceTo(player) <= radius) entities.add(e);
        }
        entities.sort(Comparator.comparingDouble(e -> e.distanceTo(player)));
        Vec3d look = player.getRotationVec(1.0f);
        int count = 0;
        for (Entity e : entities) {
            if (count++ >= limit) break;
            JsonObject o = new JsonObject();
            o.addProperty("type", e.getType().getName().getString());
            o.addProperty("distance_blocks", Math.round(e.distanceTo(player)));
            Vec3d to = e.getPos().subtract(player.getPos()).normalize();
            double dot = look.dotProduct(to);
            o.addProperty("relative_direction", dot > 0.5 ? "أمام اللاعب" : dot < -0.5 ? "خلف اللاعب" : "بجانب اللاعب");
            o.addProperty("hostile", e instanceof HostileEntity);
            if (e instanceof LivingEntity living) {
                o.addProperty("health", Math.round(living.getHealth()));
            }
            arr.add(o);
        }
        return arr;
    }

    /**
     * Real, immediate danger worth interrupting for. Deliberately strict so
     * the companion does not nag: close hostile behind/near, creeper very
     * close, critical health with a hostile around, or burning.
     */
    public static Danger detectDanger() {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null || client.player == null || client.world == null) return null;
        ClientPlayerEntity player = client.player;
        if (player.isCreative() || player.isSpectator()) return null;

        if (player.isOnFire()) {
            return new Danger("صاحبك يحترق الآن", 0);
        }
        Vec3d look = player.getRotationVec(1.0f);
        Danger worst = null;
        for (Entity e : client.world.getEntities()) {
            if (!(e instanceof HostileEntity hostile) || !hostile.isAlive()) continue;
            double dist = e.distanceTo(player);
            String type = e.getType().getName().getString();
            boolean creeper = type.toLowerCase(Locale.ROOT).contains("creeper");
            Vec3d to = e.getPos().subtract(player.getPos()).normalize();
            boolean behind = look.dotProduct(to) < -0.3;

            if (creeper && dist <= 7) {
                return new Danger("كريبر قريب جداً على بعد " + Math.round(dist) + " بلوك" + (behind ? " وخلف صاحبك" : ""), dist);
            }
            if (dist <= 6 && behind) {
                Danger d = new Danger(type + " خلف صاحبك على بعد " + Math.round(dist) + " بلوك", dist);
                if (worst == null || dist < worst.distance()) worst = d;
            } else if (dist <= 10 && player.getHealth() <= 6) {
                Danger d = new Danger("صحة صاحبك منخفضة (" + Math.round(player.getHealth()) + "/20) وفيه " + type + " قريب على بعد " + Math.round(dist) + " بلوك", dist);
                if (worst == null) worst = d;
            }
        }
        return worst;
    }

    /** Compact one-line context for periodic silent updates. Client thread. */
    public static String compactContext() {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null || client.player == null || client.world == null) return null;
        ClientPlayerEntity p = client.player;
        BlockPos pos = p.getBlockPos();
        String biome = client.world.getBiome(pos).getKey()
                .map(k -> k.getValue().getPath()).orElse("?");
        ItemStack hand = p.getMainHandStack();
        return String.format(Locale.ROOT,
                "[بيانات لعبة داخلية للسياق فقط، ليست رؤية] الموقع %d,%d,%d، الاتجاه %s، المنطقة %s، الوقت %s، الصحة %.0f/20، الجوع %d/20، بيده %s.",
                pos.getX(), pos.getY(), pos.getZ(), facing(p.getYaw()), biome,
                timeOfDay(client.world.getTimeOfDay()), p.getHealth(),
                p.getHungerManager().getFoodLevel(),
                hand.isEmpty() ? "لا شيء" : hand.getName().getString());
    }

    public static boolean isAnimal(Entity e) {
        return e instanceof AnimalEntity;
    }
}
