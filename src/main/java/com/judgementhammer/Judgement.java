package com.judgementhammer;

import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.Holder;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/** The Judged mark, its bonus damage, the splash damage (with its lightning effect) and the hit sound. */
public final class Judgement {
    // TEMPORARY: prints "[Judgement] ..." lines in the attacker's chat so we can see which parts fire.
    // Set to false once you're happy that everything works.
    private static final boolean DEBUG = true;

    private static final double MAX_RANGE = 40.0;
    private static final double AIM_TOLERANCE = 1.3;    // how close to your crosshair line a player must be
    private static final int DURATION_TICKS = 20 * 15;  // mark lasts 15 seconds
    private static final float BONUS_FRACTION = 0.30f;  // +30% damage from the judge (armor-ignoring)
    private static final float SPLASH_FRACTION = 0.10f; // 10% of a hammer hit's damage splashes to nearby players
    private static final double SPLASH_RADIUS = 4.0;    // blocks
    private static final int RING_TICKS = 8;            // how long the shockwave ring takes to expand

    /** Custom damage type used for the bonus + splash damage (its death message is "X was judged by Y"). */
    public static final ResourceKey<DamageType> JUDGED =
            ResourceKey.create(Registries.DAMAGE_TYPE, Identifier.fromNamespaceAndPath(JudgementHammerMod.MOD_ID, "judged"));

    private record Mark(UUID judge, long endTick) {}

    /** An expanding shockwave ring around a judged player. */
    private static final class Ring {
        final ResourceKey<Level> dim; final double x, y, z; int age = 0;
        Ring(ResourceKey<Level> dim, double x, double y, double z) { this.dim = dim; this.x = x; this.y = y; this.z = z; }
    }

    private static final Map<UUID, Mark> MARKS = new HashMap<>();
    private static final Map<UUID, Float> LAST_HIT_RAW = new HashMap<>(); // victim -> raw damage of latest hammer hit
    private static final Map<UUID, Long> SPLASH_TICK = new HashMap<>();   // victim -> tick the splash was applied
    private static final List<Ring> RINGS = new ArrayList<>();
    private static long ticks = 0;

    private Judgement() {}

    private static void debug(ServerPlayer to, String msg) {
        if (DEBUG) to.sendSystemMessage(Component.literal("[Judgement] " + msg));
    }

    private static DamageSource judgedSource(ServerLevel level, LivingEntity attacker) {
        Holder<DamageType> type = level.registryAccess().lookupOrThrow(Registries.DAMAGE_TYPE).getOrThrow(JUDGED);
        return new DamageSource(type, attacker, attacker);
    }

    private static boolean holdsHammer(LivingEntity e) {
        return e.getMainHandItem().is(JudgementHammerMod.JUDGEMENT_HAMMER);
    }

    private static Mark activeMark(LivingEntity target, ServerPlayer judge) {
        Mark m = MARKS.get(target.getUUID());
        if (m == null || ticks >= m.endTick() || !m.judge().equals(judge.getUUID())) return null;
        return m;
    }

    /** Finds the player you're looking at and marks them. @return true if someone was marked. */
    public static boolean tryJudge(ServerLevel level, ServerPlayer judge) {
        Vec3 eye = judge.getEyePosition();
        Vec3 look = judge.getLookAngle();

        ServerPlayer best = null;
        double bestDist = Double.MAX_VALUE;
        for (ServerPlayer other : level.players()) {
            if (other == judge || !other.isAlive() || other.isSpectator()) continue;
            Vec3 to = other.getBoundingBox().getCenter().subtract(eye);
            double along = to.dot(look);
            if (along < 0 || along > MAX_RANGE) continue;
            double off = to.subtract(look.scale(along)).length();
            if (off > AIM_TOLERANCE) continue;
            if (!judge.hasLineOfSight(other)) continue;
            if (along < bestDist) { bestDist = along; best = other; }
        }
        if (best == null) return false;

        MARKS.put(best.getUUID(), new Mark(judge.getUUID(), ticks + DURATION_TICKS));
        best.addEffect(new MobEffectInstance(MobEffects.GLOWING, 30, 0));
        debug(judge, "Judged " + best.getName().getString() + " for 15s");

        level.sendParticles(ParticleTypes.END_ROD, best.getX(), best.getY(1.0), best.getZ(), 40, 0.4, 0.9, 0.4, 0.15);
        level.sendParticles(ParticleTypes.ELECTRIC_SPARK, best.getX(), best.getY(1.0), best.getZ(), 30, 0.5, 1.0, 0.5, 0.3);
        level.playSound(null, best.getX(), best.getY(), best.getZ(), SoundEvents.BELL_BLOCK, SoundSource.PLAYERS, 2.0f, 0.5f);
        level.playSound(null, judge.getX(), judge.getY(), judge.getZ(), SoundEvents.BELL_BLOCK, SoundSource.PLAYERS, 1.0f, 0.5f);
        return true;
    }

    // ---------------------------------------------------------------- splash effects
    /** A jagged bolt of sparks between two points. */
    private static void arc(ServerLevel level, Vec3 from, Vec3 to) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        Vec3 d = to.subtract(from);
        int segs = Math.max(2, (int) (d.length() / 0.7));
        Vec3 prev = from;
        for (int i = 1; i <= segs; i++) {
            Vec3 base = from.add(d.scale(i / (double) segs));
            Vec3 p = (i == segs) ? to : base.add(rnd.nextDouble(-0.4, 0.4), rnd.nextDouble(-0.4, 0.4), rnd.nextDouble(-0.4, 0.4));
            int steps = Math.max(1, (int) (prev.distanceTo(p) / 0.25));
            for (int s = 0; s <= steps; s++) {
                Vec3 q = prev.add(p.subtract(prev).scale(s / (double) steps));
                level.sendParticles(ParticleTypes.ELECTRIC_SPARK, q.x, q.y, q.z, 1, 0, 0, 0, 0);
                if (s % 2 == 0) level.sendParticles(ParticleTypes.END_ROD, q.x, q.y, q.z, 1, 0.02, 0.02, 0.02, 0);
            }
            prev = p;
        }
    }

    /** 10% of the hit's damage to every other player within 4 blocks of the judged player, with a lightning effect. */
    private static void doSplash(ServerLevel level, ServerPlayer attacker, LivingEntity target, float hitDamage) {
        if (SPLASH_TICK.getOrDefault(target.getUUID(), -1L) == ticks) return; // already applied for this hit
        SPLASH_TICK.put(target.getUUID(), ticks);

        float splash = hitDamage * SPLASH_FRACTION;
        DamageSource judged = judgedSource(level, attacker);
        Vec3 origin = target.getBoundingBox().getCenter();

        // shockwave ring shows the splash radius on every judged hammer hit
        RINGS.add(new Ring(level.dimension(), target.getX(), target.getY(), target.getZ()));
        level.sendParticles(ParticleTypes.END_ROD, origin.x, origin.y, origin.z, 25, 0.3, 0.5, 0.3, 0.25);

        int hit = 0;
        for (ServerPlayer p : level.players()) {
            if (p == target || p == attacker || !p.isAlive() || p.isSpectator()) continue;
            if (p.distanceTo(target) > SPLASH_RADIUS) continue;

            Vec3 pc = p.getBoundingBox().getCenter();
            arc(level, origin, pc);                                                    // chain lightning to the victim
            level.sendParticles(ParticleTypes.ELECTRIC_SPARK, pc.x, pc.y, pc.z, 24, 0.35, 0.6, 0.35, 0.35);
            level.sendParticles(ParticleTypes.END_ROD, pc.x, pc.y, pc.z, 12, 0.3, 0.5, 0.3, 0.15);
            level.playSound(null, p.getX(), p.getY(), p.getZ(), JudgementHammerMod.HAMMER_HIT, SoundSource.PLAYERS, 0.6f, 1.6f);

            p.invulnerableTime = 0;
            p.hurtServer(level, judged, splash);
            hit++;
        }
        if (hit > 0) {
            level.playSound(null, target.getX(), target.getY(), target.getZ(),
                    JudgementHammerMod.HAMMER_HIT, SoundSource.PLAYERS, 0.5f, 1.3f);
        }
        debug(attacker, "Splash " + String.format("%.1f", splash) + " dmg ("
                + (int) (SPLASH_FRACTION * 100) + "% of " + String.format("%.1f", hitDamage)
                + ") to " + hit + " player(s) within " + (int) SPLASH_RADIUS + " blocks");
    }

    public static void register() {
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            ticks++;

            // Keep marked players glowing and show a halo above them
            Iterator<Map.Entry<UUID, Mark>> it = MARKS.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<UUID, Mark> entry = it.next();
                ServerPlayer target = server.getPlayerList().getPlayer(entry.getKey());
                if (target == null || !target.isAlive() || ticks >= entry.getValue().endTick()) {
                    it.remove();
                    continue;
                }
                if (ticks % 10 == 0) {
                    target.addEffect(new MobEffectInstance(MobEffects.GLOWING, 30, 0));
                }
                if (ticks % 5 == 0 && target.level() instanceof ServerLevel level) {
                    level.sendParticles(ParticleTypes.END_ROD, target.getX(), target.getY() + 2.4, target.getZ(),
                            3, 0.2, 0.05, 0.2, 0.01);
                }
            }

            // Expand the splash shockwave rings
            Iterator<Ring> rit = RINGS.iterator();
            while (rit.hasNext()) {
                Ring r = rit.next();
                ServerLevel lv = server.getLevel(r.dim);
                if (lv == null || r.age >= RING_TICKS) { rit.remove(); continue; }
                double radius = 0.6 + (SPLASH_RADIUS - 0.6) * (r.age + 1) / RING_TICKS;
                int pts = (int) (radius * 8) + 8;
                for (int i = 0; i < pts; i++) {
                    double a = Math.PI * 2 * i / pts;
                    double px = r.x + Math.cos(a) * radius, pz = r.z + Math.sin(a) * radius;
                    lv.sendParticles(ParticleTypes.END_ROD, px, r.y + 0.15, pz, 1, 0, 0.02, 0, 0);
                    if (i % 3 == 0) lv.sendParticles(ParticleTypes.ELECTRIC_SPARK, px, r.y + 0.3, pz, 1, 0.05, 0.1, 0.05, 0.02);
                }
                r.age++;
            }
        });

        // Remember the raw damage of each hammer hit (this event fires even for killing blows)
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            if (!source.is(JUDGED)
                    && source.getEntity() instanceof ServerPlayer a
                    && source.getDirectEntity() == a
                    && holdsHammer(a)) {
                LAST_HIT_RAW.put(entity.getUUID(), amount);
            }
            return true;
        });

        // Hits that don't kill: sound, splash, and the judge's bonus damage
        ServerLivingEntityEvents.AFTER_DAMAGE.register((target, source, baseDamage, damageTaken, blocked) -> {
            if (blocked || damageTaken <= 0) return;
            if (source.is(JUDGED)) return;   // our own damage never triggers more damage
            if (!(target.level() instanceof ServerLevel level)) return;
            if (!(source.getEntity() instanceof ServerPlayer attacker)) return;

            boolean hammerHit = source.getDirectEntity() == attacker && holdsHammer(attacker);
            if (hammerHit) debug(attacker, "Hammer hit on " + target.getName().getString()
                    + " (" + String.format("%.1f", damageTaken) + " dmg)");

            // Custom hit sound (smash attacks use the vanilla mace sound events, redirected by the resource pack)
            if (hammerHit && target instanceof ServerPlayer && !source.is(DamageTypes.MACE_SMASH)) {
                level.playSound(null, target.getX(), target.getY(), target.getZ(),
                        JudgementHammerMod.HAMMER_HIT, SoundSource.PLAYERS, 1.0f, 1.0f);
            }

            if (activeMark(target, attacker) == null) return;

            if (hammerHit) doSplash(level, attacker, target, damageTaken);

            // Hunted: extra damage from the judge
            if (target.isAlive()) {
                level.sendParticles(ParticleTypes.ELECTRIC_SPARK, target.getX(), target.getY(0.5), target.getZ(),
                        15, 0.3, 0.6, 0.3, 0.2);
                target.invulnerableTime = 0;
                target.hurtServer(level, judgedSource(level, attacker), damageTaken * BONUS_FRACTION);
            }
        });

        // Killing blows: the splash still happens
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (source.is(JUDGED)) return;
            if (!(entity.level() instanceof ServerLevel level)) return;
            if (!(source.getEntity() instanceof ServerPlayer attacker)) return;
            if (source.getDirectEntity() != attacker || !holdsHammer(attacker)) return;
            if (activeMark(entity, attacker) == null) return;

            Float raw = LAST_HIT_RAW.get(entity.getUUID());
            debug(attacker, "Killing blow on " + entity.getName().getString()
                    + (raw == null ? " (no hit damage recorded)" : ""));
            if (raw != null) doSplash(level, attacker, entity, raw);
        });
    }
}
