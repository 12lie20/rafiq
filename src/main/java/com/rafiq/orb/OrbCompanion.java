package com.rafiq.orb;

import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.LightmapTextureManager;
import net.minecraft.client.render.OverlayTexture;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.Heightmap;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * The golden orb (design 1): a client-side companion body that ROLLS on the
 * ground beside the player - no entity registration, so it works in any
 * world/server. Smooth acceleration, smooth turning, real rolling rotation
 * (angle = distance / radius around the axis perpendicular to travel),
 * squash on landing, idle face-the-player, and a soft blob shadow.
 *
 * Modes: FOLLOW (امش معي), STAY (وقف / خلك هنا), COME (تعال هنا).
 */
public final class OrbCompanion {
    public enum Mode { FOLLOW, STAY, GO, ATTACK }

    private static final double RADIUS = 0.45;
    private static final OrbCompanion INSTANCE = new OrbCompanion();
    public static OrbCompanion get() { return INSTANCE; }

    private volatile Mode mode = Mode.FOLLOW;
    private volatile boolean visible;
    private Vec3d pos;
    private Vec3d prevPos;
    private Vec3d velocity = Vec3d.ZERO;
    private double verticalVelocity;
    private final Quaternionf orientation = new Quaternionf();
    private double squash; // 0..1 landing squash, decays
    private boolean catchingUp;
    private Vec3d goTarget;
    private int attackTargetId = -1;
    private long attackUntilMs;
    private long lastHitMs;
    private Mode previousMode = Mode.FOLLOW;
    private enum AttackPhase { NONE, WINDUP, LUNGE, RECOIL, RECOVER }
    private AttackPhase attackPhase = AttackPhase.NONE;
    private long attackPhaseUntilMs;
    private Vec3d recoilDir = Vec3d.ZERO;
    private long lastTickMs;
    private volatile boolean speaking;
    private int currentLight = LightmapTextureManager.MAX_LIGHT_COORDINATE;
    private volatile float voiceLevel;
    public void setVoiceLevel(float level) { voiceLevel = level; }
    public void setSpeaking(boolean speaking) { this.speaking = speaking; }
    private Vec3d stuckAnchor;
    private Vec3d stayAnchor;
    private boolean playerLeftStayNotified;
    private int consecutiveNoReachRams;
    private volatile String pendingEvent;
    public String pollEvent() { String e = pendingEvent; pendingEvent = null; return e; }
    public double distanceToPlayer() {
        MinecraftClient c = MinecraftClient.getInstance();
        return pos == null || c.player == null ? -1 : pos.distanceTo(c.player.getPos());
    }
    private long stuckSinceMs;

    private OrbCompanion() {}

    public Mode mode() { return mode; }
    public void setMode(Mode mode) {
        this.mode = mode;
        if (mode == Mode.STAY && pos != null) {
            stayAnchor = pos;
            velocity = Vec3d.ZERO;
            playerLeftStayNotified = false;
            com.rafiq.core.RafiqLog.state("orb STAY anchored at " + stayAnchor);
        } else if (mode != Mode.STAY) {
            stayAnchor = null;
        }
    }
    public void setVisible(boolean visible) { this.visible = visible; }
    public boolean isVisible() { return visible && pos != null; }
    public Vec3d position() { return pos; }

    /** روح قدام/للشجرة: roll where the player is looking, then stay there. */
    public void goForward(double distance) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null || client.player == null || pos == null) return;
        Vec3d look = client.player.getRotationVec(1.0f);
        Vec3d flat = new Vec3d(look.x, 0, look.z);
        if (flat.lengthSquared() < 0.001) return;
        flat = flat.normalize();
        goTarget = new Vec3d(pos.x + flat.x * distance, pos.y, pos.z + flat.z * distance);
        mode = Mode.GO;
    }

    /** اضربهم: charge the nearest hostile and ram it, repeatedly. */
    public boolean attackNearest() {
        MinecraftClient mc0 = MinecraftClient.getInstance();
        if (mc0.targetedEntity instanceof net.minecraft.entity.mob.HostileEntity targeted
                && targeted.isAlive() && pos != null
                && targeted.getPos().distanceTo(pos) < 20) {
            attackTargetId = targeted.getId();
            attackUntilMs = System.currentTimeMillis() + 15_000;
            if (mode != Mode.ATTACK) previousMode = mode;
            mode = Mode.ATTACK;
            attackPhase = AttackPhase.WINDUP;
            attackPhaseUntilMs = System.currentTimeMillis() + 140;
            return true;
        }
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null || client.player == null || client.world == null || pos == null) return false;
        net.minecraft.entity.mob.HostileEntity best = null;
        double bestDist = 20;
        for (net.minecraft.entity.Entity e : client.world.getEntities()) {
            if (e instanceof net.minecraft.entity.mob.HostileEntity hostile && hostile.isAlive()) {
                double d = hostile.getPos().distanceTo(pos);
                if (d < bestDist) { bestDist = d; best = hostile; }
            }
        }
        if (best == null) return false;
        attackTargetId = best.getId();
        attackUntilMs = System.currentTimeMillis() + 15_000;
        if (mode != Mode.ATTACK) previousMode = mode;
        mode = Mode.ATTACK;
        attackPhase = AttackPhase.WINDUP;
        attackPhaseUntilMs = System.currentTimeMillis() + 140;
        return true;
    }

    /** تعال هنا: appear beside the player, then follow. */
    public void comeToPlayer() {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null || client.player == null) return;
        pos = besidePlayer(client);
        prevPos = pos;
        velocity = Vec3d.ZERO;
        mode = Mode.FOLLOW;
    }

    private Vec3d besidePlayer(MinecraftClient client) {
        Vec3d p = client.player.getPos();
        double yaw = Math.toRadians(client.player.getYaw());
        // Right side of the player, slightly behind.
        double rightX = -Math.cos(yaw), rightZ = -Math.sin(yaw);
        double backX = Math.sin(yaw), backZ = -Math.cos(yaw);
        double x = p.x + rightX * 1.7 + backX * 0.6;
        double z = p.z + rightZ * 1.7 + backZ * 0.6;
        double ground = groundY(client, x, z);
        return new Vec3d(x, ground + RADIUS, z);
    }

    private boolean isSolidAt(MinecraftClient client, double x, double y, double z) {
        BlockPos bp = BlockPos.ofFloored(x, y, z);
        return !client.world.getBlockState(bp).getCollisionShape(client.world, bp).isEmpty();
    }

    private double groundY(MinecraftClient client, double x, double z) {
        if (client.world == null) return client.player.getY();
        int bx = (int) Math.floor(x), bz = (int) Math.floor(z);
        // Surface near the ORB's own level, never the player's: jumping
        // must not make the orb treat the roof as its ground and leap.
        int refY = (int) Math.floor(pos == null ? client.player.getY() : pos.y);
        for (int y = refY + 1; y >= refY - 12; y--) {
            BlockState state = client.world.getBlockState(new BlockPos(bx, y, bz));
            if (!state.getCollisionShape(client.world, new BlockPos(bx, y, bz)).isEmpty()) {
                return y + 1.0;
            }
        }
        boolean underRoof = !client.world.isSkyVisible(client.player.getBlockPos());
        if (underRoof) return client.player.getY();
        double top = client.world.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, bx, bz);
        if (Math.abs(top - client.player.getY()) > 24) return client.player.getY();
        return top;
    }

    /** Called every client tick (20/s). */
    public void tick() {
        MinecraftClient client = MinecraftClient.getInstance();
        if (!visible || client == null || client.player == null || client.world == null) return;
        long now = System.currentTimeMillis();
        double dt = lastTickMs == 0 ? 0.05 : Math.min(0.1, (now - lastTickMs) / 1000.0);
        lastTickMs = now;

        if (pos == null) {
            pos = besidePlayer(client);
            prevPos = pos;
            return;
        }
        prevPos = pos;
        Vec3d playerPos = client.player.getPos();
        double distToPlayer = pos.distanceTo(playerPos);

        if (mode == Mode.STAY) {
            if (stayAnchor == null) stayAnchor = pos;
            pos = stayAnchor;
            velocity = Vec3d.ZERO;
            if (distToPlayer >= 16 && !playerLeftStayNotified) {
                playerLeftStayNotified = true;
                pendingEvent = "[STATE-EVENT] صاحبك مشى بعيد عنك (المسافة الآن "
                        + Math.round(distToPlayer) + " بلوك) وأنت ما زلت واقف مكانك في STAY.";
            } else if (distToPlayer <= 6 && playerLeftStayNotified) {
                playerLeftStayNotified = false;
                pendingEvent = "[STATE-EVENT] صاحبك رجع عندك (المسافة الآن "
                        + Math.round(distToPlayer) + " بلوك).";
            }
            return;
        }

        // Far away (teleport, respawn, dimension): quietly rejoin.
        if (distToPlayer > 28) {
            com.rafiq.core.RafiqLog.state("orb teleported reason=far mode=" + mode
                    + " dist=" + Math.round(distToPlayer));
            pos = besidePlayer(client);
            prevPos = pos;
            velocity = Vec3d.ZERO;
            return;
        }

        // Stuck in a hole or against a wall while trying to reach him:
        // quietly rejoin instead of leaving him calling forever.
        if (mode == Mode.FOLLOW && distToPlayer > 4.0) {
            if (stuckAnchor == null || pos.distanceTo(stuckAnchor) > 1.5) {
                stuckAnchor = pos;
                stuckSinceMs = now;
            } else if (now - stuckSinceMs > 3000) {
                pos = besidePlayer(client);
                prevPos = pos;
                velocity = Vec3d.ZERO;
                stuckAnchor = null;
                com.rafiq.core.RafiqLog.state("orb was stuck, rejoined player");
                return;
            }
        } else {
            stuckAnchor = null;
        }

        // Auto-defend: a hostile right on top of the player gets rammed
        // without waiting for an order, like a real companion would.
        if (mode == Mode.FOLLOW && client.world != null) {
            for (net.minecraft.entity.Entity e : client.world.getEntities()) {
                if (e instanceof net.minecraft.entity.mob.HostileEntity hostile
                        && hostile.isAlive()
                        && hostile.getPos().distanceTo(playerPos) < 4.0
                        && hostile.getPos().distanceTo(pos) < 14) {
                    attackTargetId = hostile.getId();
                    attackUntilMs = now + 12_000;
                    previousMode = mode;
                    mode = Mode.ATTACK;
                    attackPhase = AttackPhase.WINDUP;
                    attackPhaseUntilMs = now + 140;
                    com.rafiq.core.RafiqLog.state("orb auto-defending against " + hostile.getType());
                    break;
                }
            }
        }

        Vec3d desired = Vec3d.ZERO;
        if (mode == Mode.GO && goTarget != null) {
            Vec3d to = new Vec3d(goTarget.x - pos.x, 0, goTarget.z - pos.z);
            if (to.length() < 0.5) {
                setMode(Mode.STAY);
            } else {
                desired = to.normalize().multiply(Math.min(6.0, 1.5 + to.length() * 1.5));
            }
        } else if (mode == Mode.ATTACK) {
            net.minecraft.entity.Entity target = client.world.getEntityById(attackTargetId);
            long nowMs = System.currentTimeMillis();
            if (target == null || !target.isAlive() || nowMs > attackUntilMs) {
                if (target != null && !target.isAlive()) {
                    pendingEvent = "[COMBAT-RESULT] تم قتل "
                            + target.getType().getName().getString() + ".";
                }
                mode = previousMode == Mode.ATTACK ? Mode.FOLLOW : previousMode;
                if (mode == Mode.STAY) setMode(Mode.STAY);
                attackTargetId = -1;
                attackPhase = AttackPhase.NONE;
            } else {
                Vec3d to = new Vec3d(target.getX() - pos.x, 0, target.getZ() - pos.z);
                double dist = to.length();
                Vec3d dir = dist > 0.001 ? to.normalize() : new Vec3d(1, 0, 0);
                double contactDist = target.getWidth() * 0.5 + RADIUS + 0.08;
                switch (attackPhase) {
                    case WINDUP -> {
                        desired = dir.multiply(-2.2);
                        squash = Math.max(squash, 0.25);
                        if (nowMs >= attackPhaseUntilMs) attackPhase = AttackPhase.LUNGE;
                    }
                    case LUNGE -> {
                        desired = dir.multiply(11.0);
                        if (dist <= contactDist + 0.15) {
                            // Pin the orb exactly on the mob's surface: it
                            // never enters the body, so it bounces off like
                            // a ball hitting a wall.
                            pos = new Vec3d(target.getX() - dir.x * contactDist, pos.y,
                                    target.getZ() - dir.z * contactDist);
                            squash = 0.85;
                            verticalVelocity = 3.2;
                            recoilDir = dir.multiply(-1);
                            velocity = recoilDir.multiply(5.8);
                            boolean playerInReach = target.getPos().distanceTo(playerPos) < 4.5;
                            if (playerInReach) {
                                consecutiveNoReachRams = 0;
                                client.interactionManager.attackEntity(client.player, target);
                            } else if (++consecutiveNoReachRams >= 3) {
                                pendingEvent = "[COMBAT-RESULT] أوقفت الهجوم على "
                                        + target.getType().getName().getString()
                                        + " لأنه بعيد عن مدى يد صاحبك (3 محاولات بدون دمج).";
                                mode = previousMode == Mode.ATTACK ? Mode.FOLLOW : previousMode;
                                if (mode == Mode.STAY) setMode(Mode.STAY);
                                attackTargetId = -1;
                                attackPhase = AttackPhase.NONE;
                                consecutiveNoReachRams = 0;
                            }
                            client.world.addParticle(net.minecraft.particle.ParticleTypes.CRIT,
                                    target.getX(), target.getY() + 0.8, target.getZ(), 0, 0.1, 0);
                            com.rafiq.core.RafiqLog.state("orb rammed " + target.getType()
                                    + " playerInReach=" + playerInReach);
                            attackPhase = AttackPhase.RECOIL;
                            attackPhaseUntilMs = nowMs + 320;
                        }
                    }
                    case RECOIL -> {
                        desired = Vec3d.ZERO;
                        if (nowMs >= attackPhaseUntilMs) {
                            attackPhase = AttackPhase.RECOVER;
                            attackPhaseUntilMs = nowMs + 380;
                        }
                    }
                    case RECOVER -> {
                        desired = Vec3d.ZERO;
                        if (nowMs >= attackPhaseUntilMs) {
                            attackPhase = AttackPhase.WINDUP;
                            attackPhaseUntilMs = nowMs + 140;
                        }
                    }
                    default -> {
                        attackPhase = AttackPhase.WINDUP;
                        attackPhaseUntilMs = nowMs + 140;
                    }
                }
            }
        } else if (mode == Mode.FOLLOW) {
            // Independent body: it stays where it is while you look around
            // or move nearby. Only when you get properly away does it roll
            // after you, and it stops a couple of blocks short.
            double horizontalDist = Math.hypot(playerPos.x - pos.x, playerPos.z - pos.z);
            if (horizontalDist > 4.0) catchingUp = true;
            if (horizontalDist < 2.2) catchingUp = false;
            if (catchingUp) {
                Vec3d toPlayer = new Vec3d(playerPos.x - pos.x, 0, playerPos.z - pos.z);
                double speed = Math.min(7.5, 1.5 + horizontalDist * 1.4);
                desired = toPlayer.normalize().multiply(speed);
            }
        } else {
            catchingUp = false;
        }
        // Smooth acceleration / deceleration - this is the "طري" feel.
        double blend = 1.0 - Math.exp(-dt * 5.0);
        velocity = velocity.add(desired.subtract(velocity).multiply(blend));
        if (velocity.horizontalLength() < 0.02 && desired == Vec3d.ZERO) velocity = Vec3d.ZERO;

        Vec3d step = velocity.multiply(dt);
        double newX = pos.x + step.x;
        double newZ = pos.z + step.z;
        if (client.world != null && isSolidAt(client, newX, pos.y, newZ)
                && groundY(client, newX, newZ) > pos.y + 1.2) {
            if (!isSolidAt(client, newX, pos.y, pos.z)) {
                newZ = pos.z;
            } else if (!isSolidAt(client, pos.x, pos.y, newZ)) {
                newX = pos.x;
            } else {
                newX = pos.x;
                newZ = pos.z;
            }
        }
        double ground = groundY(client, newX, newZ);
        double groundCenter = ground + RADIUS - 0.02;

        double newY = pos.y;
        if (newY > groundCenter + 0.01) {
            // Rolling off an edge: fall with gravity.
            verticalVelocity -= 22.0 * dt;
            newY += verticalVelocity * dt;
            if (newY <= groundCenter) {
                newY = groundCenter;
                if (verticalVelocity < -3.5) squash = Math.min(1.0, -verticalVelocity / 9.0);
                verticalVelocity = 0;
            }
        } else {
            // Rolling uphill/downhill: hug the ground smoothly.
            double yBlend = 1.0 - Math.exp(-dt * 14.0);
            newY = newY + (groundCenter - newY) * yBlend;
            verticalVelocity = 0;
        }
        squash = Math.max(0, squash - dt * 5.0);

        if (velocity.horizontalLength() > 3.5 && client.world != null
                && Math.random() < 0.5) {
            client.world.addParticle(net.minecraft.particle.ParticleTypes.CLOUD,
                    pos.x, pos.y - RADIUS + 0.05, pos.z,
                    -velocity.x * 0.03, 0.02, -velocity.z * 0.03);
        }
        Vec3d moved = new Vec3d(newX - pos.x, 0, newZ - pos.z);
        double movedDist = moved.length();
        pos = new Vec3d(newX, newY, newZ);

        if (movedDist > 0.0005) {
            // True rolling: rotate around axis = up x direction.
            Vec3d dir = moved.normalize();
            Vector3f axis = new Vector3f((float) dir.z, 0f, (float) -dir.x).normalize();
            Quaternionf roll = new Quaternionf().fromAxisAngleRad(axis, (float) (movedDist / RADIUS));
            roll.mul(orientation);
            orientation.set(roll).normalize();
        } else {
            // Idle: ease upright and turn the face toward the player.
            double yawToPlayer = Math.atan2(playerPos.x - pos.x, playerPos.z - pos.z);
            Quaternionf target = new Quaternionf().rotateY((float) yawToPlayer);
            orientation.slerp(target, (float) (1.0 - Math.exp(-dt * 4.0)));
            orientation.normalize();
        }
    }

    // --------------------------------------------------------------- render

    public void render(WorldRenderContext context) {
        if (!visible || pos == null || prevPos == null) return;
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null) return;
        float tickDelta = context.tickCounter().getTickDelta(false);
        Vec3d renderPos = prevPos.lerp(pos, tickDelta);
        Vec3d camera = context.camera().getPos();

        MatrixStack matrices = context.matrixStack();
        matrices.push();
        matrices.translate(renderPos.x - camera.x, renderPos.y - camera.y, renderPos.z - camera.z);

        drawOrb(context, matrices);
        drawFace(context, matrices);
        matrices.pop();
    }

    private static final Identifier TEXTURE = Identifier.of("rafiq", "textures/orb.png");

    private void drawOrb(WorldRenderContext context, MatrixStack matrices) {
        double speed = velocity.horizontalLength();
        float stretch = (float) Math.min(0.10, speed * 0.012);
        float squashY = (float) (1.0 - squash * 0.28 + stretch * 0.4);
        float squashXZ = (float) (1.0 + squash * 0.18 - stretch * 0.2);
        Matrix4f matrix = matrices.peek().getPositionMatrix();
        MatrixStack.Entry entry = matrices.peek();
        VertexConsumer buffer = context.consumers().getBuffer(RenderLayer.getEntityCutoutNoCull(TEXTURE));
        int light = pos == null ? LightmapTextureManager.MAX_LIGHT_COORDINATE
                : net.minecraft.client.render.WorldRenderer.getLightmapCoordinates(
                        MinecraftClient.getInstance().world, BlockPos.ofFloored(pos));
        currentLight = light;

        int latSteps = 20, lonSteps = 28;
        for (int lat = 0; lat < latSteps; lat++) {
            double theta1 = Math.PI * lat / latSteps;
            double theta2 = Math.PI * (lat + 1) / latSteps;
            for (int lon = 0; lon < lonSteps; lon++) {
                double phi1 = Math.PI * 2 * lon / lonSteps;
                double phi2 = Math.PI * 2 * (lon + 1) / lonSteps;
                // Entity layers draw QUADS: exactly 4 vertices per cell.
                addVertex(buffer, matrix, entry, theta1, phi1, squashXZ, squashY);
                addVertex(buffer, matrix, entry, theta2, phi1, squashXZ, squashY);
                addVertex(buffer, matrix, entry, theta2, phi2, squashXZ, squashY);
                addVertex(buffer, matrix, entry, theta1, phi2, squashXZ, squashY);
            }
        }
    }

    private void addVertex(VertexConsumer buffer, Matrix4f matrix, MatrixStack.Entry entry,
                           double theta, double phi, float squashXZ, float squashY) {
        Vector3f local = new Vector3f(
                (float) (RADIUS * Math.sin(theta) * Math.cos(phi)),
                (float) (RADIUS * Math.cos(theta)),
                (float) (RADIUS * Math.sin(theta) * Math.sin(phi)));
        Vector3f normal = new Vector3f(local).normalize();
        Vector3f world = transform(local, squashXZ, squashY);
        Vector3f worldNormal = orientation.transform(new Vector3f(normal));
        float u = (float) (phi / (Math.PI * 2));
        float v = (float) (theta / Math.PI);
        buffer.vertex(matrix, world.x, world.y, world.z)
                .color(255, 255, 255, 255)
                .texture(u, v)
                .overlay(OverlayTexture.DEFAULT_UV)
                .light(currentLight)
                .normal(entry, worldNormal.x, worldNormal.y, worldNormal.z);
    }

    /** Eyes + smile as real geometry on the sphere surface; rolls with it. */
    private void drawFace(WorldRenderContext context, MatrixStack matrices) {
        Matrix4f matrix = matrices.peek().getPositionMatrix();
        VertexConsumer buffer = context.consumers().getBuffer(RenderLayer.getDebugQuads());
        long t = System.currentTimeMillis();
        boolean blinking = mode != Mode.ATTACK && (t % 3400) < 130;
        drawEye(buffer, matrix, -0.16f, 0.07f, blinking ? 0.12f : 1.0f);
        drawEye(buffer, matrix, 0.16f, 0.07f, blinking ? 0.12f : 1.0f);
        if (speaking) {
            drawMouth(buffer, matrix, Math.min(1f, voiceLevel));
            return;
        }
        int segments = 10;
        for (int i = 0; i < segments; i++) {
            double a1 = Math.PI * (1.12 + 0.76 * i / segments);
            double a2 = Math.PI * (1.12 + 0.76 * (i + 1) / segments);
            float x1 = (float) (Math.cos(a1) * 0.14f);
            float y1 = (float) (-0.05f + Math.sin(a1) * 0.10f);
            float x2 = (float) (Math.cos(a2) * 0.14f);
            float y2 = (float) (-0.05f + Math.sin(a2) * 0.10f);
            faceQuad(buffer, matrix, x1, y1, x2, y2, 0.016f);
        }
    }

    /**
     * Talking mouth: the smile itself opens and closes with the voice.
     * Dark interior between a smile-shaped upper lip and a dropping lower
     * lip, pink tongue at the bottom, thin teeth strip when wide open.
     * Not a red circle.
     */
    private void drawMouth(VertexConsumer buffer, Matrix4f matrix, float level) {
        int segments = 16;
        float halfW = 0.13f - 0.035f * level;      // narrows as it opens, like "o"
        float topY = -0.055f;
        float depth = 0.015f + 0.11f * level;       // how far the jaw drops
        // Interior: strip between upper smile arc and lower arc.
        for (int i = 0; i < segments; i++) {
            float t1 = -1f + 2f * i / segments;
            float t2 = -1f + 2f * (i + 1) / segments;
            Vector3f u1 = facePoint(t1 * halfW, topY - 0.02f * (1 - t1 * t1));
            Vector3f u2 = facePoint(t2 * halfW, topY - 0.02f * (1 - t2 * t2));
            Vector3f l1 = facePoint(t1 * halfW, topY - depth * (1 - t1 * t1) - 0.01f);
            Vector3f l2 = facePoint(t2 * halfW, topY - depth * (1 - t2 * t2) - 0.01f);
            quad(buffer, matrix, u1, u2, l2, l1, 70, 28, 22);
        }
        // Tongue: pink mound rising from the lower lip.
        if (level > 0.15f) {
            float tongueH = depth * 0.45f;
            for (int i = 0; i < segments; i++) {
                float t1 = -0.7f + 1.4f * i / segments;
                float t2 = -0.7f + 1.4f * (i + 1) / segments;
                float base1 = topY - depth * (1 - t1 * t1) - 0.01f;
                float base2 = topY - depth * (1 - t2 * t2) - 0.01f;
                Vector3f b1 = facePoint(t1 * halfW, base1);
                Vector3f b2 = facePoint(t2 * halfW, base2);
                Vector3f tp1 = facePoint(t1 * halfW, base1 + tongueH * (1 - (t1 / 0.7f) * (t1 / 0.7f)));
                Vector3f tp2 = facePoint(t2 * halfW, base2 + tongueH * (1 - (t2 / 0.7f) * (t2 / 0.7f)));
                quad(buffer, matrix, tp1, tp2, b2, b1, 225, 120, 130);
            }
        }
        // Teeth: thin white strip under the upper lip when wide open.
        if (level > 0.45f) {
            for (int i = 0; i < segments; i++) {
                float t1 = -0.8f + 1.6f * i / segments;
                float t2 = -0.8f + 1.6f * (i + 1) / segments;
                Vector3f u1 = facePoint(t1 * halfW, topY - 0.02f * (1 - t1 * t1));
                Vector3f u2 = facePoint(t2 * halfW, topY - 0.02f * (1 - t2 * t2));
                Vector3f d1 = facePoint(t1 * halfW, topY - 0.02f * (1 - t1 * t1) - 0.022f);
                Vector3f d2 = facePoint(t2 * halfW, topY - 0.02f * (1 - t2 * t2) - 0.022f);
                quad(buffer, matrix, u1, u2, d2, d1, 245, 245, 240);
            }
        }
    }

    private void quad(VertexConsumer buffer, Matrix4f matrix,
                      Vector3f a, Vector3f b, Vector3f c, Vector3f d,
                      int r, int g, int bl) {
        buffer.vertex(matrix, a.x, a.y, a.z).color(r, g, bl, 255);
        buffer.vertex(matrix, b.x, b.y, b.z).color(r, g, bl, 255);
        buffer.vertex(matrix, c.x, c.y, c.z).color(r, g, bl, 255);
        buffer.vertex(matrix, d.x, d.y, d.z).color(r, g, bl, 255);
    }

    private void drawEye(VertexConsumer buffer, Matrix4f matrix, float cx, float cy, float heightScale) {
        int segments = 14;
        float rx = 0.052f, ry = 0.095f * heightScale;
        Vector3f center = facePoint(cx, cy);
        for (int i = 0; i < segments; i++) {
            double a1 = i * Math.PI * 2 / segments;
            double a2 = (i + 1) * Math.PI * 2 / segments;
            Vector3f p1 = facePoint(cx + (float) Math.cos(a1) * rx, cy + (float) Math.sin(a1) * ry);
            Vector3f p2 = facePoint(cx + (float) Math.cos(a2) * rx, cy + (float) Math.sin(a2) * ry);
            buffer.vertex(matrix, center.x, center.y, center.z).color(18, 14, 10, 255);
            buffer.vertex(matrix, p1.x, p1.y, p1.z).color(18, 14, 10, 255);
            buffer.vertex(matrix, p2.x, p2.y, p2.z).color(18, 14, 10, 255);
            buffer.vertex(matrix, center.x, center.y, center.z).color(18, 14, 10, 255);
        }
    }

    private void faceQuad(VertexConsumer buffer, Matrix4f matrix,
                          float x1, float y1, float x2, float y2, float t) {
        Vector3f a = facePoint(x1, y1 - t);
        Vector3f b = facePoint(x1, y1 + t);
        Vector3f c = facePoint(x2, y2 + t);
        Vector3f d = facePoint(x2, y2 - t);
        buffer.vertex(matrix, a.x, a.y, a.z).color(25, 18, 12, 255);
        buffer.vertex(matrix, b.x, b.y, b.z).color(25, 18, 12, 255);
        buffer.vertex(matrix, c.x, c.y, c.z).color(25, 18, 12, 255);
        buffer.vertex(matrix, d.x, d.y, d.z).color(25, 18, 12, 255);
    }

    private Vector3f facePoint(float x, float y) {
        double z2 = RADIUS * RADIUS - x * x - y * y;
        float z = (float) Math.sqrt(Math.max(0.0001, z2)) + 0.006f;
        return orientation.transform(new Vector3f(x, y, z));
    }

    private Vector3f transform(Vector3f local, float squashXZ, float squashY) {
        Vector3f v = new Vector3f(local.x * squashXZ, local.y * squashY, local.z * squashXZ);
        return orientation.transform(v);
    }

    /**
     * Stereo pan (-1 left .. 1 right) and gain for spatial voice from the orb.
     * @return [pan, gain]
     */
    public double[] spatialAudio(MinecraftClient client) {
        if (!visible || pos == null || client.player == null) return new double[]{0, 1};
        Vec3d toOrb = pos.subtract(client.player.getEyePos());
        double dist = toOrb.length();
        Vec3d look = client.player.getRotationVec(1.0f);
        Vec3d right = new Vec3d(look.z, 0, -look.x).normalize();
        Vec3d dir = dist < 0.001 ? Vec3d.ZERO : toOrb.normalize();
        double pan = Math.max(-1, Math.min(1, dir.dotProduct(right) * 1.5));
        // Inverse-square-ish: at 16 blocks it is effectively gone, like a
        // real voice in the world, not just turned down.
        double gain = 1.0 / (1.0 + Math.pow(Math.max(0, dist - 1.5) / 2.2, 2));
        // Behind you it sounds muffled, like a real body in the world.
        double facing = dir.dotProduct(look);
        if (facing < 0) gain *= 0.65 + 0.35 * (1.0 + facing);
        return new double[]{pan, gain};
    }
}
