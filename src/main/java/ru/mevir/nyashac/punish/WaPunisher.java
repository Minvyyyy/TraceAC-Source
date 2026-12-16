package ru.mevir.nyashac.punish;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.BanList;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;
import ru.mevir.nyashac.NyashAC;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Анимации наказаний для /banWA и /kickWA.
 *
 * Анимация 1: игрок плавно улетает вверх (двигаться можно только по Y,
 * инвентарь открыть нельзя), вокруг летают частицы, играет длинный звук,
 * в конце — взрыв и бан/кик.
 *
 * Анимация 2: игрока отбрасывает в сторону и вверх, при ударе о землю
 * появляются частицы булавы (на 1.21+) и взрыв, затем бан/кик.
 *
 * Анимация 3: игрок полностью заморожен. Из земли поднимается скелет
 * (появление в стиле вардена, если сервер это поддерживает), подходит
 * сзади, бьёт ногой — игрок улетает высоко и далеко вперёд. После
 * 12 блоков полёта игрок погибает, затем бан/кик.
 */
public final class WaPunisher implements Listener {

    public enum Mode { BAN, KICK }

    private enum Anim { RISE, LAUNCH, KICK }

    /** Сколько тиков длится подъём (около 4 секунд, на 4 блока ниже). */
    private static final int RISE_TICKS = 75;
    /**
     *anim1: подъём на столько блоков за тик. Высоту двигает сервер, а не
     * зелье левитации: если игрок жмёт «вперёд», клиент отменяет движение по Y и
     * игрок висит в воздухе.
     */
    private static final double RISE_STEP = 0.09;
    /** Страховка для полёта: максимум 7 секунд. */
    private static final int LAUNCH_MAX_TICKS = 140;

    /** Анимация 3: выход скелета из земли. */
    private static final int EMERGE_TICKS = 50;
    /** Анимация 3: моб идёт за спину игрока. */
    private static final int WALK_TICKS = 30;
    /** Анимация 3: сколько тиков частицы обволакивают игрока. */
    private static final int CHARM_TICKS = 45;
    /** Анимация 3: сколько тиков частицы сжимаются перед взрывом. */
    private static final int SHRINK_TICKS = 40;
    /** Анимация 3: фаза «частицы вперёд на полблока» перед обволакиванием. */
    private static final int FORWARD_TICKS = 12;
    /** Анимация 3: фаза ухода и зарывания моба под землю после взрыва. */
    private static final int DESCEND_TICKS = 22;
    /** Анимация 3: страховка полёта. */
    private static final int FLY_MAX_TICKS = 130;
    /** Анимация 3: через сколько блоков полёта игрок погибает. */
    private static final double FLY_KILL_DISTANCE = 12.0;

    private static final class Job {
        final UUID uuid;
        final String name;
        final Anim anim;
        final Mode mode;
        final int days;
        final String reason;
        int ticks;

        /* Анимация 3. */
        int phase;
        int phaseTicks;
        Location anchor;
        Location emergeSpot;
        Location kickStart;
        Vector dir;
        double flown;
        boolean released;
        Entity skeleton;
        boolean warden;
        boolean anchorUpdated;

        Job(UUID uuid, String name, Anim anim, Mode mode, int days, String reason) {
            this.uuid = uuid;
            this.name = name;
            this.anim = anim;
            this.mode = mode;
            this.days = days;
            this.reason = reason;
        }
    }

    private final NyashAC plugin;
    private final Map<UUID, Job> jobs = new ConcurrentHashMap<>();
    private BukkitTask task;

    public WaPunisher(NyashAC plugin) {
        this.plugin = plugin;
        this.task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    public void stop() {
        if (task != null) {
            task.cancel();
            task = null;
        }
        for (Job job : jobs.values()) {
            removeMob(job);
        }
        jobs.clear();
    }

    public boolean isBusy(UUID uuid) {
        return jobs.containsKey(uuid);
    }

    /** animation: 1, 2, 3 или 4. 0 — случайная. */
    public void start(Player player, int animation, Mode mode, int days, String reason) {
        if (player == null || !player.isOnline()) return;
        if (jobs.containsKey(player.getUniqueId())) return;
        Anim anim;
        if (animation == 1) anim = Anim.RISE;
        else if (animation == 2) anim = Anim.LAUNCH;
        else if (animation == 3) anim = Anim.KICK;
        else {
            int pick = ThreadLocalRandom.current().nextInt(3);
            anim = pick == 0 ? Anim.RISE
                    : pick == 1 ? Anim.LAUNCH : Anim.KICK;
        }

        String why = (reason == null || reason.isBlank()) ? "Подозрительное поведение" : reason;

        Job job = new Job(player.getUniqueId(), player.getName(), anim, mode,
                Math.max(0, days), why);
        jobs.put(player.getUniqueId(), job);

        if (anim == Anim.RISE) {
            player.setFallDistance(0);
            playSound(player.getLocation(), "ENTITY_WITHER_SPAWN", 1.0f, 1.0f);
            playSound(player.getLocation(), "BLOCK_BEACON_ACTIVATE", 1.0f, 1.5f);
        } else if (anim == Anim.LAUNCH) {
            Vector dir = player.getLocation().getDirection().setY(0);
            if (dir.lengthSquared() < 1.0E-4) dir = new Vector(0, 0, 1);
            dir.normalize();
            // Вправо от взгляда + вверх.
            Vector right = new Vector(-dir.getZ(), 0, dir.getX()).multiply(1.25);
            Vector push = right.setY(1.15);
            player.setVelocity(push);
            playSound(player.getLocation(), "ENTITY_WIND_BURST", 1.2f, 1.1f);
            playSound(player.getLocation(), "ENTITY_ENDER_DRAGON_GROWL", 0.7f, 1.4f);
        } else if (anim == Anim.KICK) {
            startKick(player, job);
        }
    }

    // ================== АНИМАЦИЯ 3: СКЕЛЕТ ==================

    private void startKick(Player player, Job job) {
        Location anchor = player.getLocation().clone();
        Vector dir = anchor.getDirection().setY(0);
        if (dir.lengthSquared() < 1.0E-4) dir = new Vector(0, 0, 1);
        dir.normalize();

        job.anchor = anchor.clone();
        job.dir = dir.clone();
        job.phase = 0;
        job.phaseTicks = 0;

        // Моб выходит из земли ровно на уровне ног игрока. Отдельный поиск
        // поверхности не нужен: если за спиной есть ступенька на 1 блок выше,
        // такой поиск поднимал моба на блок в воздух.
        Location emerge = anchor.clone().subtract(dir.clone().multiply(4.0));
        emerge.setY(anchor.getY());
        job.emergeSpot = emerge.clone();

        Location spawn = emerge.clone().add(0, -2.6, 0);
        spawn.setYaw(yawFor(dir));
        spawn.setPitch(0f);
        job.skeleton = spawnMob(job, spawn);
        if (job.skeleton != null) {
            job.skeleton.teleport(spawn);
        }

        playMobSound(job, emerge, 1.1f, 0.8f, "ENTITY_WARDEN_AMBIENT", "ENTITY_SKELETON_AMBIENT");
        playMobSound(job, emerge, 0.9f, 0.8f, "ENTITY_WARDEN_HEARTBEAT", "ENTITY_SKELETON_STEP");
        playSound(emerge, "BLOCK_SCULK_SPREAD", 1.0f, 0.8f);
    }

    private boolean tickKick(Player player, Job job) {
        job.phaseTicks++;
        if (player != null && player.isOnline()) {
            clearBadEffects(player);
        } else if (job.phase < 3) {
            return true;
        }

        if (job.phase == 0) {
            // Первые 0.5 сек игрок может падать по Y. Как только он зафиксирован,
            // берём его реальную позицию — моб выходит из земли уже под ним.
            if (!job.anchorUpdated && job.phaseTicks >= 21) {
                job.anchorUpdated = true;
                if (player != null && player.isOnline()) {
                    Location nowLoc = player.getLocation();
                    job.anchor = nowLoc.clone();
                    Location emerge = nowLoc.clone().subtract(job.dir.clone().multiply(4.0));
                    emerge.setY(nowLoc.getY());
                    job.emergeSpot = emerge.clone();
                }
            }
            // Скелет медленно выходит из земли.
            double p = Math.min(1.0, job.phaseTicks / (double) EMERGE_TICKS);
            Location loc = job.emergeSpot.clone().add(0, -2.6 + 2.6 * p, 0);
            moveMob(job, loc, job.dir);
            emergeParticles(job, p);
            if (job.phaseTicks % 10 == 0) {
                playMobSound(job, loc, 1.0f, 0.8f, "ENTITY_WARDEN_AMBIENT", "ENTITY_SKELETON_AMBIENT");
                playMobSound(job, loc, 0.9f, 0.7f, "ENTITY_WARDEN_HEARTBEAT", "ENTITY_SKELETON_STEP");
                playSound(loc, "BLOCK_SCULK_SPREAD", 1.0f, 0.8f);
            }
            if (job.phaseTicks >= EMERGE_TICKS) {
                job.phase = 1;
                job.phaseTicks = 0;
            }
            return false;
        }

        if (job.phase == 1) {
            // Идёт за спину игрока (1 блок сзади).
            Location from = job.emergeSpot.clone();
            Location to = job.anchor.clone().subtract(job.dir.clone().multiply(1.1));
            double p = Math.min(1.0, job.phaseTicks / (double) WALK_TICKS);
            Location loc = from.clone().add(to.clone().subtract(from).multiply(p));
            moveMob(job, loc, job.dir);
            if (job.phaseTicks % 6 == 0) {
                playMobSound(job, loc, 0.7f, 1.0f, "ENTITY_WARDEN_STEP", "ENTITY_SKELETON_STEP");
                playSound(loc, "BLOCK_STONE_STEP", 0.7f, 1.0f);
                footDust(job, loc);
            }
            if (job.phaseTicks >= WALK_TICKS) {
                job.phase = 2;
                job.phaseTicks = 0;
            }
            return false;
        }

        if (job.phase == 2) {
            // Частицы вперёд на полблока: поток из таза моба сдвигается к игроку.
            Location behind = job.anchor.clone().subtract(job.dir.clone().multiply(1.4));
            moveMob(job, behind, job.dir);
            forwardParticles(job, player);
            if (job.phaseTicks >= FORWARD_TICKS) {
                job.phase = 3;
                job.phaseTicks = 0;
            }
            return false;
        }

        if (job.phase == 3) {
            // Обволакивание: белые частицы из таза моба летят к игроку и облепляют его.
            Location behind = job.anchor.clone().subtract(job.dir.clone().multiply(1.4));
            if (job.phaseTicks == 1) {
                playMobSound(job, behind, 1.3f, 0.7f, "ENTITY_WARDEN_ROAR", "ENTITY_SKELETON_AMBIENT");
            }
            moveMob(job, behind, job.dir);
            charmParticles(job, player);

            if (job.phaseTicks >= CHARM_TICKS) {
                // Частицы полностью обволокли игрока — бан или кик.
                if (player != null && player.isOnline()) {
                    punish(job, player);
                } else {
                    applyBan(job);
                }
                job.phase = 4;
                job.phaseTicks = 0;
            }
            return false;
        }

        if (job.phase == 4) {
            // Частицы сжимаются, потом взрыв.
            double shrink = Math.min(1.0, job.phaseTicks / (double) SHRINK_TICKS);
            shrinkParticles(job, shrink);
            if (job.phaseTicks >= SHRINK_TICKS) {
                Location loc = playerCenter(job);
                if (loc != null) {
                    explode(loc);
                    playSound(loc, "ENTITY_LIGHTNING_BOLT_THUNDER", 0.7f, 1.3f);
                }
                job.phase = 5;
                job.phaseTicks = 0;
            }
            return false;
        }

        // Фаза 5: моб уходит и зарывается под землю.
        descendMob(job);
        if (job.phaseTicks >= DESCEND_TICKS) {
            removeMob(job);
            return true;
        }
        return false;
    }

    /** Убирает эффекты, которые накладывает варден и другие мобы. */
    private void clearBadEffects(Player player) {
        for (String name : new String[]{"DARKNESS", "BLINDNESS", "SLOWNESS", "WEAKNESS",
                "HUNGER", "NAUSEA", "POISON", "WITHER", "MINING_FATIGUE"}) {
            PotionEffectType type = potionByName(name);
            if (type == null) continue;
            try {
                player.removePotionEffect(type);
            } catch (Throwable ignored) {
            }
        }
    }

    /** Ищет тип эффекта по имени (в новых версиях это не enum). */
    private static PotionEffectType potionByName(String name) {
        try {
            java.lang.reflect.Method m = PotionEffectType.class.getMethod("getByName", String.class);
            return (PotionEffectType) m.invoke(null, name);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Звук своего моба: у вардена звуки вардена, у скелета — скелета. */
    private void playMobSound(Job job, Location loc, float volume, float pitch,
                              String wardenSound, String skeletonSound) {
        if (job.warden) {
            playFirstSound(loc, volume, pitch, wardenSound, "ENTITY_WARDEN_AMBIENT");
        } else {
            playFirstSound(loc, volume, pitch, skeletonSound, "ENTITY_SKELETON_AMBIENT");
        }
    }

    /** Где находится игрок (или где он стоял, если уже вышел). */
    private Location playerCenter(Job job) {
        if (job.anchor == null) return null;
        return job.anchor.clone().add(0, 1.0, 0);
    }

    private Location mobPelvis(Job job) {
        if (job.skeleton == null || job.skeleton.isDead()) return null;
        return job.skeleton.getLocation().add(0, 1.0, 0);
    }

    /** Белые частицы: поток из таза моба и облако вокруг игрока, плотнее с прогрессом. */
    private void charmParticles(Job job, Player player) {
        Location target = playerCenter(job);
        if (target == null) return;
        World world = target.getWorld();
        if (world == null) return;

        double progress = Math.min(1.0, job.phaseTicks / (double) CHARM_TICKS);

        // Поток частиц идёт от вардена к игроку.
        Location from = mobPelvis(job);
        if (from != null && from.getWorld() == world) {
            int stream = 6;
            for (int i = 0; i < stream; i++) {
                double t = (job.phaseTicks * 0.07 + i / (double) stream) % 1.0;
                Location p = from.clone().add(target.clone().subtract(from).multiply(t));
                p.add(Math.sin(t * 6.0 + job.phaseTicks * 0.4) * 0.15,
                        Math.cos(t * 5.0 + job.phaseTicks * 0.3) * 0.10,
                        Math.cos(t * 6.0 + job.phaseTicks * 0.4) * 0.15);
                dust(world, p, 255, 255, 255, 0.9f);
            }
        }

        // Круг вокруг игрока появляется не сразу: он растёт от маленького и редкого.
        if (progress <= 0.2) return;
        double grow = (progress - 0.2) / 0.8;
        int count = (int) Math.round(1 + 24 * grow * grow);
        double radius = 0.35 + 0.95 * grow;
        for (int i = 0; i < count; i++) {
            double a = Math.random() * Math.PI * 2;
            double b = Math.acos(2 * Math.random() - 1);
            Location p = target.clone().add(
                    Math.sin(b) * Math.cos(a) * radius,
                    Math.cos(b) * radius * 0.85,
                    Math.sin(b) * Math.sin(a) * radius);
            dust(world, p, 255, 255, 255, 0.8f);
        }
    }

    /** Облако из белых частиц сжимается к центру игрока. */
    private void shrinkParticles(Job job, double shrink) {
        Location target = playerCenter(job);
        if (target == null) return;
        World world = target.getWorld();
        if (world == null) return;

        double radius = 1.6 * (1.0 - shrink);
        for (int i = 0; i < 46; i++) {
            double a = Math.random() * Math.PI * 2;
            double b = Math.acos(2 * Math.random() - 1);
            Location p = target.clone().add(
                    Math.sin(b) * Math.cos(a) * radius,
                    Math.cos(b) * radius * 0.85,
                    Math.sin(b) * Math.sin(a) * radius);
            dust(world, p, 255, 255, 255, 0.9f);
        }
        if (job.phaseTicks % 4 == 0) {
            playFirstSound(target, 0.8f, 1.4f, "BLOCK_AMETHYST_BLOCK_CHIME");
        }
    }

    /** Частицы вперёд на полблока: поток из таза моба сдвигается к игроку. */
    private void forwardParticles(Job job, Player player) {
        Location target = playerCenter(job);
        if (target == null) return;
        World world = target.getWorld();
        if (world == null) return;
        Location from = mobPelvis(job);
        if (from == null || from.getWorld() != world) from = job.anchor.clone().subtract(job.dir.clone().multiply(1.4)).add(0, 1.0, 0);
        Location endpoint = target.clone().subtract(job.dir.clone().multiply(0.5));
        int stream = 8;
        for (int i = 0; i < stream; i++) {
            double t = (job.phaseTicks * 0.12 + i / (double) stream) % 1.0;
            Location p = from.clone().add(endpoint.clone().subtract(from).multiply(t));
            p.add(Math.sin(t * 7.0 + job.phaseTicks * 0.5) * 0.12,
                    Math.cos(t * 6.0 + job.phaseTicks * 0.4) * 0.08,
                    Math.cos(t * 7.0 + job.phaseTicks * 0.5) * 0.12);
            dust(world, p, 255, 255, 255, 0.85f);
        }
        if (job.phaseTicks % 4 == 0) {
            playFirstSound(endpoint, 0.6f, 1.5f, "BLOCK_AMETHYST_BLOCK_CHIME");
        }
    }

    /** Моб уходит и зарывается под землю после взрыва. */
    private void descendMob(Job job) {
        if (job.skeleton == null) return;
        Location base = job.emergeSpot != null ? job.emergeSpot.clone() : job.skeleton.getLocation();
        double progress = Math.min(1.0, job.phaseTicks / (double) DESCEND_TICKS);
        // Раньше здесь был +1.0: после взрыва моб подпрыгивал на блок вверх.
        Location loc = base.clone().add(0, -2.6 * progress, 0);
        // Чуть сдвигаем назад, как будто уходит.
        loc.add(job.dir.clone().multiply(-0.6 * progress));
        moveMob(job, loc, job.dir);
        World world = loc.getWorld();
        if (world != null) {
            if (job.phaseTicks % 3 == 0) {
                emergeParticles(job, 1.0 - progress);
            }
            if (job.phaseTicks % 6 == 0) {
                playMobSound(job, loc, 0.8f, 0.7f, "ENTITY_WARDEN_AMBIENT", "ENTITY_SKELETON_AMBIENT");
                playSound(loc, "BLOCK_SCULK_SPREAD", 0.7f, 0.7f);
            }
        }
    }

    private void releaseKick(Job job, Player player) {
        job.released = true;
        Vector push = job.dir.clone().multiply(1.25).setY(1.9);
        player.setVelocity(push);
        player.setFallDistance(0f);

        Location loc = player.getLocation();
        playFirstSound(loc, 1.4f, 0.7f, "ENTITY_PLAYER_ATTACK_CRIT", "ENTITY_GENERIC_EXPLODE");
        playFirstSound(loc, 1.2f, 0.6f, "ENTITY_GENERIC_EXPLODE", "ENTITY_SKELETON_HURT");

        World world = loc.getWorld();
        if (world == null) return;
        world.spawnParticle(Particle.CRIT, loc, 40, 0.6, 0.6, 0.6, 0.4);
        world.spawnParticle(Particle.CLOUD, loc, 12, 0.4, 0.2, 0.4, 0.05);
        Particle sweep = particle("SWEEP_ATTACK", "SWEEP");
        if (sweep != null) {
            world.spawnParticle(sweep, loc.clone().add(0, 1.0, 0), 4, 0.6, 0.3, 0.6, 0.0);
        }
    }

    private void kill(Job job, Player player) {
        jobs.remove(job.uuid, job);
        removeMob(job);
        try {
            player.setHealth(0.0);
        } catch (Throwable ignored) {
        }
        playFirstSound(player.getLocation(), 1.2f, 0.7f, "ENTITY_GENERIC_EXPLODE", "ENTITY_LIGHTNING_BOLT_THUNDER");
        punish(job, player);
    }

    private void emergeParticles(Job job, double progress) {
        Location base = job.emergeSpot;
        World world = base != null ? base.getWorld() : null;
        if (world == null) return;

        Location point = base.clone().add(0, 0.3 + 1.4 * progress, 0);
        Particle block = particle("BLOCK", "BLOCK_CRACK");
        BlockData data = sculkData();
        if (block != null && data != null) {
            world.spawnParticle(block, point, 14, 0.6, 0.3, 0.6, 0.02, data);
        }
        Particle soul = particle("SCULK_SOUL", "SOUL");
        if (soul != null) {
            world.spawnParticle(soul, point, 3, 0.4, 0.2, 0.4, 0.01);
        }
        Particle smoke = particle("LARGE_SMOKE", "SMOKE_LARGE", "SMOKE");
        if (smoke != null) {
            world.spawnParticle(smoke, point, 2, 0.3, 0.2, 0.3, 0.01);
        }
        dust(world, point, 60, 90, 140, 1.0f);
    }

    private void footDust(Job job, Location loc) {
        World world = loc.getWorld();
        if (world == null) return;
        Particle smoke = particle("LARGE_SMOKE", "SMOKE_LARGE", "SMOKE");
        if (smoke != null) {
            world.spawnParticle(smoke, loc.clone().add(0, 0.1, 0), 2, 0.2, 0.05, 0.2, 0.01);
        }
        dust(world, loc.clone().add(0, 0.1, 0), 50, 80, 120, 0.8f);
    }

    private void flightTrail(Player player, Job job) {
        World world = player.getWorld();
        Location loc = player.getLocation();
        for (int i = 0; i < 3; i++) {
            dust(world, loc.clone().add(
                    (Math.random() - 0.5) * 0.8,
                    (Math.random() - 0.5) * 0.8,
                    (Math.random() - 0.5) * 0.8), 200, 235, 255, 1.0f);
        }
        if (job.phaseTicks % 6 == 0) {
            world.spawnParticle(Particle.CLOUD, loc, 3, 0.3, 0.3, 0.3, 0.02);
        }
    }

    private Entity spawnMob(Job job, Location loc) {
        World world = loc.getWorld();
        if (world == null) return null;
        // Варден есть только на 1.19+. На старых серверах берём скелета.
        EntityType type = null;
        for (String name : new String[]{"WARDEN", "SKELETON"}) {
            try {
                type = EntityType.valueOf(name);
                break;
            } catch (Throwable ignored) {
            }
        }
        if (type == null) return null;
        job.warden = type.name().equals("WARDEN");
        try {
            Entity entity = world.spawnEntity(loc, type);
            if (entity instanceof LivingEntity living) {
                living.setAI(false);
                living.setInvulnerable(true);
                living.setSilent(true);
                living.setCanPickupItems(false);
                living.setRemoveWhenFarAway(false);
                try {
                    living.setCollidable(false);
                } catch (Throwable ignored) {
                }
            }
            try {
                entity.setGravity(false);
            } catch (Throwable ignored) {
            }
            try {
                entity.setPersistent(false);
            } catch (Throwable ignored) {
            }
            return entity;
        } catch (Throwable t) {
            plugin.getLogger().warning("[WaPunisher] Не удалось создать моба: " + t.getMessage());
            return null;
        }
    }

    private void moveMob(Job job, Location loc, Vector facing) {
        if (job.skeleton == null || job.skeleton.isDead()) return;
        Location target = loc.clone();
        target.setYaw(yawFor(facing));
        target.setPitch(0f);
        try {
            job.skeleton.teleport(target);
        } catch (Throwable ignored) {
        }
    }

    private void removeMob(Job job) {
        if (job == null || job.skeleton == null) return;
        Entity e = job.skeleton;
        try {
            if (e instanceof LivingEntity le) {
                try { le.setInvulnerable(false); } catch (Throwable ignored) {}
            }
            e.remove();
        } catch (Throwable ignored) {
        }
        try {
            // Fallback: если remove() не сработал, убиваем и телепортируем в void.
            if (!e.isDead() && e.isValid()) {
                if (e instanceof LivingEntity le) {
                    try { le.setHealth(0.0); } catch (Throwable ignored) {}
                }
                try { e.teleport(new Location(e.getWorld(), 0, -1000, 0)); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {
        }
        job.skeleton = null;
    }

    private static float yawFor(Vector dir) {
        return (float) Math.toDegrees(Math.atan2(-dir.getX(), dir.getZ()));
    }

    private static BlockData sculkData() {
        for (String name : new String[]{"SCULK", "SOUL_SOIL", "DIRT"}) {
            try {
                return Material.valueOf(name).createBlockData();
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    // ================== ОБЩИЙ ТИК ==================

    private void tick() {
        if (jobs.isEmpty()) return;
        List<Job> done = new ArrayList<>();

        for (Job job : jobs.values()) {
            Player player = Bukkit.getPlayer(job.uuid);
            boolean online = player != null && player.isOnline();
            // После бана анимация 3 доигрывает угасание частиц и взрыв.
            if (!online && !(job.anim == Anim.KICK && job.phase >= 4)) {
                done.add(job);
                continue;
            }
            // Анимация 3: позиция фиксируется в onMove, телепортация в воздух не нужна.
            job.ticks++;

            if (job.anim == Anim.RISE) {
                riseTick(player);
                riseParticles(player, job);
                if (job.ticks >= RISE_TICKS) {
                    Location loc = player.getLocation().add(0, 1.0, 0);
                    explode(loc);
                    playSound(loc, "ENTITY_LIGHTNING_BOLT_THUNDER", 0.8f, 1.2f);
                    punish(job, player);
                    done.add(job);
                }
            } else if (job.anim == Anim.LAUNCH) {
                launchTrail(player, job);
                boolean landed = job.ticks > 8 && player.isOnGround();
                if (landed || job.ticks >= LAUNCH_MAX_TICKS) {
                    Location loc = player.getLocation();
                    maceBurst(loc);
                    punish(job, player);
                    done.add(job);
                }
            } else if (job.anim == Anim.KICK) {
                if (tickKick(player, job)) {
                    done.add(job);
                }
            }
        }

        for (Job job : done) {
            removeMob(job);
            jobs.remove(job.uuid, job);
        }
    }

    /**
     * Подъём в anim1 двигает сервер: позиция по Y приходит к игроку каждый тик,
     * поэтому ходьба «вперёд» больше не отменяет подъём. X и Z держит onMove.
     */
    private void riseTick(Player player) {
        Location loc = player.getLocation();
        double target = loc.getY() + RISE_STEP;
        World world = loc.getWorld();
        if (world != null) {
            int headY = (int) Math.floor(target + 1.8);
            try {
                if (world.getBlockAt(loc.getBlockX(), headY, loc.getBlockZ()).getType().isSolid()) {
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
        Location next = loc.clone();
        next.setY(target);
        player.teleport(next);
        player.setFallDistance(0);
    }

    // ================== ЧАСТИЦЫ ==================

    private void riseParticles(Player player, Job job) {
        World world = player.getWorld();
        Location base = player.getLocation();
        double step = Math.PI * 2 / 12.0;

        for (int i = 0; i < 12; i++) {
            double angle = job.ticks * 0.28 + i * step;
            double radius = 1.25;
            Location point = base.clone().add(
                    Math.cos(angle) * radius,
                    0.5 + Math.sin(job.ticks * 0.18 + i) * 0.6,
                    Math.sin(angle) * radius);
            dust(world, point, 175, 235, 255, 1.2f);
            if (i % 4 == 0) {
                world.spawnParticle(Particle.END_ROD, point, 1, 0, 0, 0, 0.01);
            }
        }

        if (job.ticks % 2 == 0) {
            for (int i = 0; i < 8; i++) {
                double angle = -job.ticks * 0.2 + i * (Math.PI * 2 / 8.0);
                Location point = base.clone().add(
                        Math.cos(angle) * 1.75,
                        0.3 + (i % 3) * 0.7,
                        Math.sin(angle) * 1.75);
                dust(world, point, 40, 95, 255, 1.0f);
            }
        }

        if (job.ticks % 10 == 0) {
            playSound(base, "BLOCK_AMETHYST_BLOCK_CHIME", 0.8f, 1.6f);
        }
    }

    private void launchTrail(Player player, Job job) {
        World world = player.getWorld();
        Location loc = player.getLocation();
        for (int i = 0; i < 3; i++) {
            dust(world, loc.clone().add(
                    (Math.random() - 0.5) * 0.6,
                    (Math.random() - 0.5) * 0.6,
                    (Math.random() - 0.5) * 0.6), 200, 245, 255, 1.0f);
        }
        if (job.ticks % 3 == 0) {
            world.spawnParticle(Particle.CLOUD, loc, 2, 0.2, 0.2, 0.2, 0.02);
        }
    }

    /** Частица цветной пыли: DUST на 1.21+, REDSTONE на 1.20.x. */
    private void dust(World world, Location loc, int r, int g, int b, float size) {
        Particle particle = dustParticle();
        if (particle == null || world == null) return;
        world.spawnParticle(particle, loc, 1, 0, 0, 0, 0,
                new Particle.DustOptions(Color.fromRGB(r, g, b), size));
    }

    private static Particle dustParticle() {
        return particle("DUST", "REDSTONE");
    }

    /** Первая существующая частица из списка (имена меняются между версиями). */
    private static Particle particle(String... names) {
        for (String name : names) {
            try {
                return Particle.valueOf(name);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private void explode(Location loc) {
        World world = loc.getWorld();
        if (world == null) return;
        Particle emitter = particle("EXPLOSION_EMITTER", "EXPLOSION_HUGE", "EXPLOSION");
        if (emitter != null) {
            world.spawnParticle(emitter, loc, 4, 1.0, 0.6, 1.0);
        }
        Particle burst = particle("EXPLOSION", "EXPLOSION_LARGE", "EXPLOSION_NORMAL");
        if (burst != null) {
            world.spawnParticle(burst, loc, 6, 1.2, 1.0, 1.2);
        }
        world.spawnParticle(Particle.CRIT, loc, 30, 1.0, 0.6, 1.0, 0.2);
        playSound(loc, "ENTITY_GENERIC_EXPLODE", 1.6f, 0.8f);
    }

    private void maceBurst(Location loc) {
        World world = loc.getWorld();
        if (world == null) return;

        BlockData heavy = null;
        try {
            heavy = Material.valueOf("HEAVY_CORE").createBlockData();
        } catch (Throwable ignored) {
        }

        Particle blockParticle = particle("BLOCK", "BLOCK_CRACK");
        if (heavy != null && blockParticle != null) {
            // Частицы как от удара булавой о землю.
            world.spawnParticle(blockParticle, loc, 90, 1.5, 0.3, 1.5, 0.3, heavy);
            world.spawnParticle(blockParticle, loc, 50, 2.6, 0.1, 2.6, 0.1, heavy);
            playSound(loc, "ENTITY_MACE_SMASH_GROUND_HEAVY", 1.3f, 1.0f);
        }
        explode(loc);
    }

    private void playSound(Location loc, String name, float volume, float pitch) {
        try {
            World world = loc.getWorld();
            if (world == null) return;
            world.playSound(loc, Sound.valueOf(name), volume, pitch);
        } catch (Throwable ignored) {
        }
    }

    /** Играет первый существующий на этой версии звук из списка. */
    private void playFirstSound(Location loc, float volume, float pitch, String... names) {
        World world = loc.getWorld();
        if (world == null) return;
        for (String name : names) {
            try {
                world.playSound(loc, Sound.valueOf(name), volume, pitch);
                return;
            } catch (Throwable ignored) {
            }
        }
    }

    // ================== БАН / КИК ==================

    private void punish(Job job, Player player) {
        String term = job.days > 0 ? "\n§7Срок: §e" + job.days + " дн." : (job.mode == Mode.BAN ? "\n§7Срок: §4навсегда" : "");
        String message = "§8[§1Deap§9AC§8]\n§7Причина: §c" + job.reason + term;

        applyBan(job);

        if (plugin.getAimTracker() != null) {
            plugin.getAimTracker().resetSmoothedProbability(player.getUniqueId());
        }
        // VL и лестница после кика античитом не сбрасываются — только мягкая
        // вероятность окон. Это же делает PenaltyManager при следующем входе.
        if (plugin.getPenaltyManager() != null) {
            plugin.getPenaltyManager().markAnticheatKick(job.uuid);
        }
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (player.isOnline()) player.kick(Component.text(message));
        });
    }

    /** Выдаёт бан из данных задачи. Работает и когда игрок уже вышел. */
    private void applyBan(Job job) {
        if (job.mode != Mode.BAN) return;
        Date expires = job.days > 0
                ? new Date(System.currentTimeMillis() + job.days * 86_400_000L)
                : null;
        try {
            Bukkit.getBanList(BanList.Type.NAME).addBan(job.name, job.reason, expires, "DeapAC");
        } catch (Throwable t) {
            plugin.getLogger().warning("[WaPunisher] Не удалось добавить бан: " + t.getMessage());
        }
    }

    // ================== ЗАПРЕТЫ ВО ВРЕМЯ АНИМАЦИИ ==================

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onMove(PlayerMoveEvent event) {
        Job job = jobs.get(event.getPlayer().getUniqueId());
        if (job == null) return;
        Location from = event.getFrom();
        Location to = event.getTo();
        if (to == null) return;

        if (job.anim == Anim.KICK) {
            if (job.released) return;
            // Анимация 3: первые 20 тиков (0.5 сек) игрок может падать по Y,
            // X и Z зафиксированы, прыгать вверх нельзя.
            if (job.ticks <= 20) {
                Location fixed = to.clone();
                fixed.setX(from.getX());
                fixed.setZ(from.getZ());
                if (to.getY() > from.getY()) fixed.setY(from.getY());
                event.setTo(fixed);
                blockJumpUp(event.getPlayer(), from, to);
                return;
            }
            // После 0.5 сек игрок полностью заморожен.
            event.setTo(from.clone());
            blockJumpUp(event.getPlayer(), from, to);
            return;
        }

        if (job.anim != Anim.RISE) return;
        boolean moved = from.getX() != to.getX() || from.getZ() != to.getZ();
        boolean jumped = to.getY() > from.getY();
        if (moved || jumped) {
            Location fixed = to.clone();
            fixed.setX(from.getX());
            fixed.setZ(from.getZ());
            if (jumped) fixed.setY(from.getY());
            event.setTo(fixed);
        }
        if (jumped) blockJumpUp(event.getPlayer(), from, to);
    }

    /** Прыжок во время анимации: гасит вертикальную скорость вверх. */
    private void blockJumpUp(Player player, Location from, Location to) {
        if (to.getY() <= from.getY()) return;
        Vector v = player.getVelocity();
        if (v.getY() > 0) {
            player.setVelocity(new Vector(v.getX(), 0, v.getZ()));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryOpen(InventoryOpenEvent event) {
        if (jobs.containsKey(event.getPlayer().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player player && jobs.containsKey(player.getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Job current = jobs.get(event.getPlayer().getUniqueId());
        // Анимация 3 после обволакивания доигрывает без игрока: частицы сжимаются и взрываются.
        if (current != null && current.anim == Anim.KICK && current.phase >= 2) {
            if (current.mode == Mode.BAN) applyBan(current);
            return;
        }
        Job job = jobs.remove(event.getPlayer().getUniqueId());
        if (job == null) return;
        removeMob(job);
        // Вышел посреди анимации — бан всё равно выдаётся.
        if (job.mode == Mode.BAN) {
            applyBan(job);
            plugin.getLogger().info("[WaPunisher] Игрок " + job.name
                    + " вышел во время анимации — бан выдан.");
        }
    }
}
