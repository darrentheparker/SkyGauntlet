package net.creepercity.skygauntlet;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.title.Title;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.util.Vector;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;

/**
 * SkyGauntlet v3.0.0 - Chaotic Non-Linear Void Parkour for Creeper City.
 * Features:
 *  - 10 handcrafted 17x18x24 non-linear modules (Left/Right/Up/Down, zero ladder spam, anti-repeat picker).
 *  - Dynamic Hazards: Sweeping Firewalls, Falling Meteor Strikes, Phasing Ghost Platforms,
 *    Crosswind Gusts, Precision Lime Bullseye Pads, Instant Walk-Over Slime & Gold Strips, Crumbling Trail.
 *  - Distance-based automatic progression + 4-module preload ahead + CreeperCore gbank/sg_in integration.
 */
public class SkyGauntlet implements Listener, CommandExecutor, TabCompleter {

    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final String PLAYING_TAG = "sg_in";
    private static final int LANE_SPACING = 36;
    private static final int START_Y = 100;
    private static final int START_Z = 40;
    private static final int LOBBY_Y = 121;
    private static final int PRELOAD_AHEAD = 4;

    private final JavaPlugin plugin;
    private World world;
    private String worldName = "skygauntlet";
    private String moneyObjective = "gbank";
    private int perIslandPay = 30;
    private int tierBonusPay = 175;
    private int raceWinPay = 500;
    private int recordBonusPay = 250;
    private int soloLives = 3;
    private int raceTargetIslands = 15;
    private int raceCountdownSeconds = 12;

    private final List<ModuleDef> modules = new ArrayList<>();
    private final Map<String, SpongeSchem> schemCache = new HashMap<>();

    private final Map<UUID, Run> soloRuns = new HashMap<>();
    private int nextSoloLane = 10;

    private final List<UUID> raceQueue = new ArrayList<>();
    private RaceMatch activeRace = null;
    private int raceCountdown = -1;

    private final Map<Location, Long> crumblingBlocks = new ConcurrentHashMap<>();
    private final Map<UUID, Long> padCooldown = new HashMap<>();
    private final Map<UUID, Long> hitCooldown = new HashMap<>();
    private final List<MeteorStrike> activeMeteors = new ArrayList<>();

    private File recordsFile;
    private YamlConfiguration recordsCfg;
    private int allTimeBestIslands = 0;
    private String allTimeBestHolder = "None";

    private BukkitTask mainTask;
    private final Random rng = new Random();

    public SkyGauntlet(JavaPlugin plugin) {
        this.plugin = plugin;
        loadConfig();
        loadRecords();
        extractDefaultResources();
        loadModules();
        setupWorld();
        startTickLoop();
    }

    public void loadConfig() {
        ConfigurationSection sec = plugin.getConfig().getConfigurationSection("skygauntlet");
        if (sec != null) {
            worldName = sec.getString("world", "skygauntlet");
            moneyObjective = sec.getString("payout.objective", "gbank");
            perIslandPay = sec.getInt("payout.per-island", 30);
            tierBonusPay = sec.getInt("payout.tier-bonus", 175);
            raceWinPay = sec.getInt("payout.race-win", 500);
            recordBonusPay = sec.getInt("payout.record-bonus", 250);
            soloLives = sec.getInt("solo-lives", 3);
            raceTargetIslands = sec.getInt("race-target-islands", 15);
            raceCountdownSeconds = sec.getInt("race-countdown", 12);
        }
    }

    private void loadRecords() {
        recordsFile = new File(plugin.getDataFolder(), "skygauntlet_records.yml");
        recordsCfg = YamlConfiguration.loadConfiguration(recordsFile);
        allTimeBestIslands = recordsCfg.getInt("record.islands", 0);
        allTimeBestHolder = recordsCfg.getString("record.player", "None");
    }

    private void saveRecords() {
        try {
            recordsCfg.set("record.islands", allTimeBestIslands);
            recordsCfg.set("record.player", allTimeBestHolder);
            recordsCfg.save(recordsFile);
        } catch (IOException e) {
            plugin.getLogger().warning("[SkyGauntlet] Could not save records: " + e.getMessage());
        }
    }

    private void extractDefaultResources() {
        File modDir = new File(plugin.getDataFolder(), "skygauntlet/modules");
        if (!modDir.exists()) modDir.mkdirs();

        String[] defaults = {
            "skygauntlet/modules.json",
            "skygauntlet/modules/t1_zigzag_bullseye.schem",
            "skygauntlet/modules/t1_sweeper_gauntlet.schem",
            "skygauntlet/modules/t2_meteor_alley.schem",
            "skygauntlet/modules/t2_phasing_steps.schem",
            "skygauntlet/modules/t2_spiral_tower.schem",
            "skygauntlet/modules/t3_crosswind_beams.schem",
            "skygauntlet/modules/t3_precision_bullseye.schem",
            "skygauntlet/modules/t3_ice_slalom.schem",
            "skygauntlet/modules/t4_chaos_foundry.schem",
            "skygauntlet/modules/t4_obsidian_tempest.schem"
        };
        for (String res : defaults) {
            if (plugin.getResource(res) != null) {
                plugin.saveResource(res, true);
            }
        }
    }

    private void loadModules() {
        modules.clear();
        schemCache.clear();
        registerModule("t1_zigzag_bullseye", "Zigzag Bullseye", 1, false,
            "Weave Left -> Up -> Right & hit the Lime Bullseye Pad!", Hazard.BULLSEYE);
        registerModule("t1_sweeper_gauntlet", "Sweeper Gauntlet", 1, false,
            "Jump over the Sweeping Firewalls & weave around the floor pits!", Hazard.SWEEPER);
        registerModule("t2_meteor_alley", "Meteor Alley", 2, false,
            "Dodge the Red Warning Tiles before Meteors slam down!", Hazard.METEOR);
        registerModule("t2_phasing_steps", "Phasing Ghost Steps", 2, false,
            "Time your jumps across blinking Cyan & Orange platforms!", Hazard.PHASING);
        registerModule("t2_spiral_tower", "Spiral Sky Tower", 2, true,
            "Climb Left up the tower, sprint the high bridge & drop onto Slime!");
        registerModule("t3_crosswind_beams", "Crosswind Beams", 3, true,
            "Counter-strafe against the Sideways Wind Gusts!", Hazard.WIND);
        registerModule("t3_precision_bullseye", "Precision Bullseyes", 3, true,
            "Land directly on each glowing Lime Bullseye to super-boost!", Hazard.BULLSEYE);
        registerModule("t3_ice_slalom", "Glacier Slalom", 3, false,
            "Drift around the Ice Barriers & jump the Sweeper!", Hazard.SWEEPER);
        registerModule("t4_chaos_foundry", "Chaos Foundry", 4, true,
            "Dodge the Firewall, time the Ghost Platforms & hit Slime!", Hazard.SWEEPER, Hazard.PHASING);
        registerModule("t4_obsidian_tempest", "Obsidian Tempest", 4, true,
            "FULL CHAOS! Meteors + Wind Gusts + Bullseye Boost!", Hazard.METEOR, Hazard.WIND, Hazard.BULLSEYE);

        plugin.getLogger().info("[SkyGauntlet v3] Loaded " + schemCache.size() + " chaotic parkour modules.");
    }

    private void registerModule(String id, String name, int tier, boolean crumble, String hint, Hazard... hazards) {
        File f = new File(plugin.getDataFolder(), "skygauntlet/modules/" + id + ".schem");
        if (!f.exists()) {
            plugin.getLogger().warning("[SkyGauntlet] Missing module schematic: " + f.getName());
            return;
        }
        try {
            SpongeSchem schem = SpongeSchem.load(f);
            schemCache.put(id, schem);
            modules.add(new ModuleDef(id, name, tier, 4, 4, 24, crumble, hint, EnumSet.copyOf(
                hazards.length == 0 ? EnumSet.noneOf(Hazard.class) : Arrays.asList(hazards))));
        } catch (Exception e) {
            plugin.getLogger().warning("[SkyGauntlet] Failed to load " + f.getName() + ": " + e.getMessage());
        }
    }

    private void setupWorld() {
        world = Bukkit.getWorld(worldName);
        if (world == null) {
            WorldCreator wc = new WorldCreator(worldName);
            wc.generator(new VoidGen());
            wc.generateStructures(false);
            world = wc.createWorld();
        }
        if (world != null) {
            world.setDifficulty(Difficulty.PEACEFUL);
            world.setTime(6000);
            world.setStorm(false);
            buildLobbyDeck();
        }
    }

    private void buildLobbyDeck() {
        for (int x = -5; x <= 5; x++) {
            for (int z = -5; z <= 5; z++) {
                boolean border = Math.abs(x) == 5 || Math.abs(z) == 5;
                Material mat = border ? Material.GOLD_BLOCK
                    : ((x + z) % 2 == 0 ? Material.SMOOTH_QUARTZ : Material.QUARTZ_BRICKS);
                world.getBlockAt(x, LOBBY_Y - 1, z).setType(mat, false);
                if (border && (Math.abs(x) == 5 && Math.abs(z) == 5)) {
                    world.getBlockAt(x, LOBBY_Y, z).setType(Material.SEA_LANTERN, false);
                }
            }
        }
        world.getBlockAt(0, LOBBY_Y - 1, 0).setType(Material.EMERALD_BLOCK, false);
    }

    public void shutdown() {
        if (mainTask != null) mainTask.cancel();
        for (UUID uid : new ArrayList<>(soloRuns.keySet())) {
            Player p = Bukkit.getPlayer(uid);
            if (p != null) leavePlayer(p, false);
        }
        if (activeRace != null) {
            for (UUID uid : new ArrayList<>(activeRace.runs.keySet())) {
                Player p = Bukkit.getPlayer(uid);
                if (p != null) leavePlayer(p, false);
            }
            activeRace = null;
        }
    }

    // =========================================================================
    // COMMANDS
    // =========================================================================

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (args.length >= 1 && args[0].equalsIgnoreCase("leave")) {
            Player target = (args.length >= 2 && (sender.hasPermission("skygauntlet.admin") || sender.hasPermission("creepergames.admin")))
                ? Bukkit.getPlayerExact(args[1])
                : (sender instanceof Player p ? p : null);
            if (target != null) leavePlayer(target, true);
            return true;
        }
        if (!(sender instanceof Player p)) {
            sender.sendMessage("Only players can run Sky Gauntlet.");
            return true;
        }
        if (args.length == 0 || args[0].equalsIgnoreCase("join") || args[0].equalsIgnoreCase("race")) {
            joinRaceQueue(p);
            return true;
        }
        if (args[0].equalsIgnoreCase("solo")) {
            startSoloRun(p);
            return true;
        }
        if (args[0].equalsIgnoreCase("status")) {
            p.sendMessage(MM.deserialize("<aqua><bold>Sky Gauntlet v3</bold> <gray>• Record: <gold>"
                + allTimeBestIslands + " islands</gold> by <yellow>" + allTimeBestHolder
                + "</yellow> • Modules: <green>" + modules.size() + "</green>"));
            return true;
        }
        p.sendMessage(MM.deserialize("<yellow>Usage: /skygauntlet <solo|join|leave|status>"));
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        if (args.length == 1) return List.of("solo", "join", "race", "leave", "status");
        return List.of();
    }

    // =========================================================================
    // SOLO & MULTIPLAYER RACE LIFECYCLE
    // =========================================================================

    public void startSoloRun(Player p) {
        if (modules.isEmpty()) {
            p.sendMessage(MM.deserialize("<red>No Sky Gauntlet module schematics are loaded!"));
            return;
        }
        leavePlayer(p, false);

        int laneIdx = nextSoloLane++;
        if (nextSoloLane > 60) nextSoloLane = 10;
        int laneX = laneIdx * LANE_SPACING;

        Run run = new Run(p.getUniqueId(), laneX, true, soloLives, null);
        soloRuns.put(p.getUniqueId(), run);

        prepPlayerForRun(p, run);
        for (int i = 0; i < PRELOAD_AHEAD; i++) {
            appendNextModule(run, pickModuleForIndex(i, run.recentIds));
        }

        Location spawnLoc = new Location(world, laneX + 8.5, START_Y + 5.1, START_Z + 1.5, 0f, 0f);
        run.lastCheckpoint = spawnLoc.clone();
        p.teleport(spawnLoc);

        p.showTitle(Title.title(
            MM.deserialize("<aqua><bold>SKY GAUNTLET"),
            MM.deserialize("<yellow>Solo Chaos • <white>" + run.placed.get(0).def.hint),
            Title.Times.times(Duration.ofMillis(200), Duration.ofMillis(2200), Duration.ofMillis(400))
        ));
        p.playSound(p.getLocation(), Sound.ENTITY_ENDER_DRAGON_FLAP, 0.8f, 1.3f);
    }

    public void joinRaceQueue(Player p) {
        if (modules.isEmpty()) {
            p.sendMessage(MM.deserialize("<red>No Sky Gauntlet module schematics are loaded!"));
            return;
        }
        if (raceQueue.contains(p.getUniqueId())) {
            p.sendMessage(MM.deserialize("<yellow>You are already queued for Sky Gauntlet Race!"));
            return;
        }
        if (activeRace != null) {
            p.sendMessage(MM.deserialize("<red>A race is already underway! Try <aqua>/skygauntlet solo</aqua> or wait a moment."));
            return;
        }
        leavePlayer(p, false);

        raceQueue.add(p.getUniqueId());
        p.addScoreboardTag(PLAYING_TAG);
        p.teleport(new Location(world, 0.5, LOBBY_Y + 0.1, 0.5, 0f, 0f));
        p.setGameMode(GameMode.ADVENTURE);
        p.sendMessage(MM.deserialize("<aqua><bold>[Sky Gauntlet]</bold> <green>Joined Race Queue! <gray>("
            + raceQueue.size() + "/8) — Use <yellow>/skygauntlet solo</yellow> for instant solo play."));

        if (raceQueue.size() >= 1 && raceCountdown < 0) {
            raceCountdown = raceCountdownSeconds;
        }
    }

    private void launchRaceMatch() {
        raceQueue.removeIf(uid -> Bukkit.getPlayer(uid) == null);
        if (raceQueue.isEmpty()) {
            raceCountdown = -1;
            return;
        }
        List<ModuleDef> sharedSeq = new ArrayList<>();
        Deque<String> hist = new ArrayDeque<>();
        for (int i = 0; i < raceTargetIslands + PRELOAD_AHEAD + 2; i++) {
            sharedSeq.add(pickModuleForIndex(i, hist));
        }

        RaceMatch match = new RaceMatch(sharedSeq);
        activeRace = match;

        int laneNum = 0;
        for (UUID uid : new ArrayList<>(raceQueue)) {
            Player p = Bukkit.getPlayer(uid);
            if (p == null) continue;
            int laneX = -(++laneNum) * LANE_SPACING;
            Run run = new Run(uid, laneX, false, 1, sharedSeq);
            match.runs.put(uid, run);

            prepPlayerForRun(p, run);
            for (int i = 0; i < PRELOAD_AHEAD; i++) {
                appendNextModule(run, sharedSeq.get(i));
            }
            Location spawnLoc = new Location(world, laneX + 8.5, START_Y + 5.1, START_Z + 1.5, 0f, 0f);
            run.lastCheckpoint = spawnLoc.clone();
            p.teleport(spawnLoc);

            p.showTitle(Title.title(
                MM.deserialize("<gold><bold>GAUNTLET RACE!"),
                MM.deserialize("<yellow>First to clear <green>" + raceTargetIslands + " islands</green> wins $" + raceWinPay + "!"),
                Title.Times.times(Duration.ofMillis(200), Duration.ofMillis(2400), Duration.ofMillis(400))
            ));
            p.playSound(p.getLocation(), Sound.ENTITY_WITHER_SPAWN, 0.5f, 1.5f);
        }
        raceQueue.clear();
        raceCountdown = -1;
    }

    private void prepPlayerForRun(Player p, Run run) {
        p.addScoreboardTag(PLAYING_TAG);
        p.setGameMode(GameMode.ADVENTURE);
        p.getInventory().clear();
        p.setHealth(20.0);
        p.setFoodLevel(20);
        p.setFallDistance(0f);
        for (PotionEffect pe : p.getActivePotionEffects()) p.removePotionEffect(pe.getType());

        run.bossBar = BossBar.bossBar(
            MM.deserialize("<aqua><bold>Island 1</bold> <dark_gray>• <green>Warm-Up Chaos"),
            0f, BossBar.Color.BLUE, BossBar.Overlay.PROGRESS
        );
        p.showBossBar(run.bossBar);
    }

    public void leavePlayer(Player p, boolean teleportSpawn) {
        UUID uid = p.getUniqueId();
        raceQueue.remove(uid);

        Run solo = soloRuns.remove(uid);
        if (solo != null) cleanupRun(p, solo);

        if (activeRace != null) {
            Run r = activeRace.runs.remove(uid);
            if (r != null) cleanupRun(p, r);
            if (activeRace.runs.isEmpty()) activeRace = null;
        }

        p.removeScoreboardTag(PLAYING_TAG);
        if (teleportSpawn) Bukkit.dispatchCommand(p, "spawn");
    }

    private void cleanupRun(Player p, Run run) {
        if (run.bossBar != null) p.hideBossBar(run.bossBar);
        p.getInventory().clear();
        for (PotionEffect pe : p.getActivePotionEffects()) p.removePotionEffect(pe.getType());
        for (PlacedModule pm : run.placed) clearPlacedModule(pm);
        run.placed.clear();
    }

    // =========================================================================
    // ANTI-REPEAT MODULE PICKER & PASTING
    // =========================================================================

    private ModuleDef pickModuleForIndex(int index, Deque<String> recentIds) {
        int maxTier = tierForIndex(index);
        List<ModuleDef> freshCurrent = new ArrayList<>();
        List<ModuleDef> freshAllowed = new ArrayList<>();
        List<ModuleDef> fallback = new ArrayList<>();

        for (ModuleDef m : modules) {
            if (m.tier <= maxTier) {
                fallback.add(m);
                if (!recentIds.contains(m.id)) {
                    freshAllowed.add(m);
                    if (m.tier == maxTier) freshCurrent.add(m);
                }
            }
        }
        ModuleDef chosen;
        if (!freshCurrent.isEmpty() && rng.nextDouble() < 0.70) {
            chosen = freshCurrent.get(rng.nextInt(freshCurrent.size()));
        } else if (!freshAllowed.isEmpty()) {
            chosen = freshAllowed.get(rng.nextInt(freshAllowed.size()));
        } else {
            chosen = fallback.get(rng.nextInt(fallback.size()));
        }
        recentIds.addLast(chosen.id);
        while (recentIds.size() > 3) recentIds.removeFirst();
        return chosen;
    }

    private int tierForIndex(int idx) {
        if (idx < 2) return 1;
        if (idx < 6) return 2;
        if (idx < 11) return 3;
        return 4;
    }

    private String tierName(int tier) {
        return switch (tier) {
            case 1 -> "<green>Warm-Up Chaos";
            case 2 -> "<aqua>Meteor & Ghost Zone";
            case 3 -> "<light_purple>Tempest Gauntlet";
            default -> "<red>Obsidian Overdrive";
        };
    }

    private void appendNextModule(Run run, ModuleDef def) {
        SpongeSchem schem = schemCache.get(def.id);
        if (schem == null) return;

        int originX = run.laneX;
        int originY = START_Y;
        int originZ = run.placed.isEmpty()
            ? START_Z
            : run.placed.get(run.placed.size() - 1).originZ + run.placed.get(run.placed.size() - 1).def.length;

        schem.paste(world, originX, originY, originZ);
        PlacedModule pm = new PlacedModule(def, originX, originY, originZ,
            originX + 8, originY + def.exitY, originZ + def.length - 2,
            schem.width, schem.height, schem.length);

        // Cache Cyan & Orange phasing block locations for fast blinking!
        if (def.hazards.contains(Hazard.PHASING)) {
            for (int x = originX; x < originX + pm.w; x++) {
                for (int y = originY; y < originY + pm.h; y++) {
                    for (int z = originZ; z < originZ + pm.l; z++) {
                        Material t = world.getBlockAt(x, y, z).getType();
                        if (t == Material.CYAN_CONCRETE) pm.phaseA.add(new Location(world, x, y, z));
                        else if (t == Material.ORANGE_CONCRETE) pm.phaseB.add(new Location(world, x, y, z));
                    }
                }
            }
        }
        run.placed.add(pm);
    }

    private void clearPlacedModule(PlacedModule pm) {
        for (int x = pm.originX; x < pm.originX + pm.w; x++) {
            for (int y = pm.originY; y < pm.originY + pm.h; y++) {
                for (int z = pm.originZ; z < pm.originZ + pm.l; z++) {
                    Block b = world.getBlockAt(x, y, z);
                    if (!b.getType().isAir()) b.setType(Material.AIR, false);
                }
            }
        }
    }

    // =========================================================================
    // INSTANT WALK-OVER PADS, BULLSEYES & DISTANCE PROGRESSION
    // =========================================================================

    private Run getActiveRun(UUID uid) {
        Run r = soloRuns.get(uid);
        if (r != null) return r;
        return activeRace != null ? activeRace.runs.get(uid) : null;
    }

    @EventHandler
    public void onMove(PlayerMoveEvent e) {
        Player p = e.getPlayer();
        if (!p.getWorld().equals(world)) return;
        Run run = getActiveRun(p.getUniqueId());
        if (run == null || run.currentIdx >= run.placed.size()) return;

        Location loc = e.getTo();
        PlacedModule cur = run.placed.get(run.currentIdx);
        long now = System.currentTimeMillis();

        // 1. DISTANCE-BASED AUTOMATIC PROGRESSION
        if (loc.getZ() >= cur.originZ + cur.l - 3.2 && loc.getY() >= cur.originY + 2.5) {
            advanceIsland(p, run);
            return;
        }

        // 2. INSTANT WALK-OVER PADS (Slime, Gold Speed, Lime Bullseye)
        Block b1 = loc.clone().subtract(0, 0.12, 0).getBlock();
        Block b2 = loc.clone().subtract(0, 0.45, 0).getBlock();
        Material m1 = b1.getType();
        Material m2 = b2.getType();

        if (m1 == Material.SLIME_BLOCK || m2 == Material.SLIME_BLOCK) {
            if (now - padCooldown.getOrDefault(p.getUniqueId(), 0L) > 500) {
                padCooldown.put(p.getUniqueId(), now);
                Vector look = loc.getDirection().setY(0);
                if (look.lengthSquared() < 0.01) look = new Vector(0, 0, 1);
                look.normalize();
                p.setVelocity(new Vector(look.getX() * 0.55, 0.96, Math.max(0.70, look.getZ() * 0.90)));
                p.playSound(loc, Sound.ENTITY_SLIME_JUMP, 1.0f, 1.25f);
                world.spawnParticle(Particle.CLOUD, loc, 14, 0.4, 0.1, 0.4, 0.05);
            }
        } else if (m1 == Material.LIME_CONCRETE || m2 == Material.LIME_CONCRETE) {
            // Precision Bullseye Super-Boost (launches smoothly toward where you're looking!)
            if (now - padCooldown.getOrDefault(p.getUniqueId(), 0L) > 550) {
                padCooldown.put(p.getUniqueId(), now);
                Vector look = loc.getDirection().setY(0);
                if (look.lengthSquared() < 0.01) look = new Vector(0, 0, 1);
                look.normalize();
                p.setVelocity(new Vector(look.getX() * 0.85, 0.88, Math.max(0.55, look.getZ() * 0.85)));
                p.playSound(loc, Sound.BLOCK_NOTE_BLOCK_CHIME, 1.0f, 1.6f);
                world.spawnParticle(Particle.HAPPY_VILLAGER, loc.clone().add(0, 0.4, 0), 18, 0.4, 0.3, 0.4, 0.1);
                p.sendActionBar(MM.deserialize("<green><bold>★ BULLSEYE BOOST! ★"));
            }
        } else if (m1 == Material.GOLD_BLOCK || m2 == Material.GOLD_BLOCK) {
            p.addPotionEffect(new PotionEffect(PotionEffectType.SPEED, 65, 1, false, false, true));
            if (now - padCooldown.getOrDefault(p.getUniqueId(), 0L) > 650) {
                padCooldown.put(p.getUniqueId(), now);
                p.playSound(loc, Sound.ENTITY_BREEZE_WIND_BURST, 0.65f, 1.6f);
                world.spawnParticle(Particle.ELECTRIC_SPARK, loc, 12, 0.35, 0.1, 0.35, 0.06);
            }
        }

        // 3. CRUMBLING TRAIL (Tier 2+ crumbling modules)
        if (cur.def.crumble && m1 != Material.AIR
            && m1 != Material.SLIME_BLOCK && m1 != Material.GOLD_BLOCK && m1 != Material.LIME_CONCRETE
            && m1 != Material.SEA_LANTERN && m1 != Material.SMOOTH_QUARTZ
            && m1 != Material.CYAN_CONCRETE && m1 != Material.ORANGE_CONCRETE) {
            int relZ = b1.getZ() - cur.originZ;
            if (relZ >= 4 && relZ <= cur.l - 5) {
                Location bLoc = b1.getLocation();
                if (!crumblingBlocks.containsKey(bLoc)) {
                    long crumbleMs = Math.max(850L, 1900L - (run.cleared * 40L));
                    crumblingBlocks.put(bLoc, now + crumbleMs);
                }
            }
        }
    }

    // =========================================================================
    // MAIN TICK LOOP — DYNAMIC HAZARDS (Sweeper, Meteor, Phasing, Wind, Crumble)
    // =========================================================================

    private void startTickLoop() {
        mainTask = new BukkitRunnable() {
            int tick = 0;

            @Override
            public void run() {
                tick++;
                long now = System.currentTimeMillis();

                // 1. Race Lobby Countdown
                if (tick % 10 == 0 && raceCountdown >= 0) {
                    if (raceQueue.isEmpty()) raceCountdown = -1;
                    else if (raceCountdown == 0) launchRaceMatch();
                    else {
                        for (UUID uid : raceQueue) {
                            Player qp = Bukkit.getPlayer(uid);
                            if (qp != null) {
                                qp.sendActionBar(MM.deserialize("<gold>Race starting in <yellow><bold>"
                                    + raceCountdown + "s</bold></yellow> <gray>(" + raceQueue.size() + " players)"));
                                if (raceCountdown <= 5) qp.playSound(qp.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 0.8f, 1.2f);
                            }
                        }
                        raceCountdown--;
                    }
                }

                // 2. Process all active runs
                for (UUID uid : new ArrayList<>(soloRuns.keySet())) {
                    Run r = soloRuns.get(uid);
                    if (r != null) tickRunHazards(r, tick, now);
                }
                if (activeRace != null) {
                    for (UUID uid : new ArrayList<>(activeRace.runs.keySet())) {
                        Run r = activeRace.runs.get(uid);
                        if (r != null) tickRunHazards(r, tick, now);
                    }
                }

                // 3. Process Active Meteor Warnings & Impacts
                processMeteors(now);

                // 4. Process Crumbling Blocks
                processCrumbling(now);
            }
        }.runTaskTimer(plugin, 2L, 2L);
    }

    private void tickRunHazards(Run run, int tick, long now) {
        Player p = Bukkit.getPlayer(run.playerId);
        if (p == null || !p.isOnline() || run.currentIdx >= run.placed.size()) return;
        PlacedModule cur = run.placed.get(run.currentIdx);

        // Void Fall Check
        if (p.getLocation().getY() < cur.originY - 8) {
            handleFall(p, run);
            return;
        }

        // A. SWEEPING FIREWALLS (Moving laser bar across Z=5..19 at Y=originY+5!)
        if (cur.def.hazards.contains(Hazard.SWEEPER)) {
            int cycle = 28;
            int step = tick % cycle;
            int relZ = step < 14 ? (5 + step) : (5 + (28 - step));
            int worldZ = cur.originZ + relZ;
            int y = cur.originY + 5;
            for (int x = cur.originX + 4; x <= cur.originX + 12; x++) {
                world.spawnParticle(Particle.FLAME, x + 0.5, y + 0.3, worldZ + 0.5, 2, 0.15, 0.1, 0.15, 0.01);
            }
            // Hit check: player must JUMP over the firewall!
            Location pl = p.getLocation();
            if (Math.abs(pl.getZ() - (worldZ + 0.5)) < 0.75 && pl.getY() < y + 0.9 && pl.getY() >= y - 0.8) {
                if (now - hitCooldown.getOrDefault(p.getUniqueId(), 0L) > 800) {
                    hitCooldown.put(p.getUniqueId(), now);
                    p.setVelocity(new Vector((rng.nextBoolean() ? 0.35 : -0.35), 0.45, -0.55));
                    p.playSound(pl, Sound.ENTITY_BLAZE_SHOOT, 1.0f, 1.0f);
                    p.sendActionBar(MM.deserialize("<red><bold>⚠ HIT BY FIREWALL! Jump over it!"));
                }
            }
        }

        // B. PHASING GHOST PLATFORMS (Toggles Cyan & Orange on a 36-tick rhythm!)
        if (cur.def.hazards.contains(Hazard.PHASING)) {
            int phase = tick % 36;
            if (phase == 0) {
                for (Location l : cur.phaseA) l.getBlock().setType(Material.CYAN_CONCRETE, false);
                for (Location l : cur.phaseB) l.getBlock().setType(Material.AIR, false);
            } else if (phase == 12) {
                // Flash Cyan glass warning before disappearing!
                for (Location l : cur.phaseA) l.getBlock().setType(Material.CYAN_STAINED_GLASS, false);
            } else if (phase == 18) {
                for (Location l : cur.phaseA) l.getBlock().setType(Material.AIR, false);
                for (Location l : cur.phaseB) l.getBlock().setType(Material.ORANGE_CONCRETE, false);
            } else if (phase == 30) {
                // Flash Orange glass warning before disappearing!
                for (Location l : cur.phaseB) l.getBlock().setType(Material.ORANGE_STAINED_GLASS, false);
            }
        }

        // C. FALLING METEOR STRIKES (Spawns a red warning tile ahead of player every ~1.2s!)
        if (cur.def.hazards.contains(Hazard.METEOR) && tick % 6 == 0) {
            Location pl = p.getLocation();
            int tx = pl.getBlockX() + rng.nextInt(5) - 2;
            int tz = pl.getBlockZ() + rng.nextInt(6) + 1;
            if (tx >= cur.originX + 2 && tx <= cur.originX + 14 && tz >= cur.originZ + 3 && tz <= cur.originZ + 19) {
                for (int ty = cur.originY + 8; ty >= cur.originY + 3; ty--) {
                    Block b = world.getBlockAt(tx, ty, tz);
                    if (!b.getType().isAir() && b.getType() != Material.RED_CONCRETE && b.getType() != Material.SEA_LANTERN) {
                        Material orig = b.getType();
                        b.setType(Material.RED_CONCRETE, false);
                        activeMeteors.add(new MeteorStrike(b.getLocation(), orig, now + 1050L, p.getUniqueId()));
                        p.playSound(b.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 0.6f, 1.5f);
                        break;
                    }
                }
            }
        }

        // D. TELEGRAPHED CROSSWIND GUSTS (Pushes sideways every 2.4s!)
        if (cur.def.hazards.contains(Hazard.WIND)) {
            int wStep = tick % 24;
            boolean pushRight = ((tick / 24) % 2 == 0);
            if (wStep == 14) {
                p.sendActionBar(MM.deserialize(pushRight
                    ? "<aqua><bold>» WIND GUST RIGHT! Strafe Left! »"
                    : "<aqua><bold>« WIND GUST LEFT! Strafe Right! «"));
                p.playSound(p.getLocation(), Sound.ENTITY_BREEZE_INHALE, 0.8f, 1.2f);
            } else if (wStep >= 18 && wStep <= 21) {
                double pushX = pushRight ? 0.24 : -0.24;
                Vector v = p.getVelocity();
                p.setVelocity(new Vector(v.getX() + pushX, v.getY(), v.getZ()));
                world.spawnParticle(Particle.CLOUD, p.getLocation().add(pushRight ? -1.5 : 1.5, 1, 0), 8, 0.2, 0.5, 0.8, 0.08);
            }
        }
    }

    private void processMeteors(long now) {
        Iterator<MeteorStrike> it = activeMeteors.iterator();
        while (it.hasNext()) {
            MeteorStrike ms = it.next();
            if (now >= ms.impactAt) {
                Block b = ms.loc.getBlock();
                if (b.getType() == Material.RED_CONCRETE) {
                    b.setType(ms.originalMat, false);
                }
                world.spawnParticle(Particle.EXPLOSION, ms.loc.clone().add(0.5, 1.0, 0.5), 1);
                world.playSound(ms.loc, Sound.BLOCK_ANVIL_LAND, 0.7f, 0.8f);
                Player p = Bukkit.getPlayer(ms.targetPlayer);
                if (p != null && p.getWorld().equals(world) && p.getLocation().distanceSquared(ms.loc.clone().add(0.5, 1.0, 0.5)) < 4.0) {
                    p.setVelocity(new Vector((rng.nextBoolean() ? 0.45 : -0.45), 0.55, -0.45));
                    p.sendActionBar(MM.deserialize("<red><bold>☄ SMASHED BY METEOR!"));
                }
                it.remove();
            } else {
                world.spawnParticle(Particle.FLAME, ms.loc.clone().add(0.5, 1.2, 0.5), 2, 0.2, 0.1, 0.2, 0.01);
            }
        }
    }

    private void advanceIsland(Player p, Run run) {
        run.cleared++;
        int oldTier = tierForIndex(run.cleared - 1);
        int newTier = tierForIndex(run.cleared);

        payPlayer(p, perIslandPay);
        p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1.0f, 1.2f + Math.min(0.6f, run.cleared * 0.03f));
        world.spawnParticle(Particle.HAPPY_VILLAGER, p.getLocation().add(0, 1, 0), 14, 0.5, 0.5, 0.5, 0.1);

        if (newTier > oldTier) {
            payPlayer(p, tierBonusPay);
            p.showTitle(Title.title(
                MM.deserialize(tierName(newTier)),
                MM.deserialize("<gold>TIER " + newTier + " UNLOCKED! <green>+$" + tierBonusPay),
                Title.Times.times(Duration.ofMillis(150), Duration.ofMillis(1600), Duration.ofMillis(300))
            ));
            p.playSound(p.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 0.8f, 1.2f);
        }

        if (run.solo && run.cleared > allTimeBestIslands) {
            allTimeBestIslands = run.cleared;
            allTimeBestHolder = p.getName();
            saveRecords();
            if (!run.beatRecordThisRun) {
                run.beatRecordThisRun = true;
                payPlayer(p, recordBonusPay);
                Bukkit.broadcast(MM.deserialize("<gold><bold>★ NEW SKY GAUNTLET RECORD! </bold></gold><yellow>"
                    + p.getName() + "</yellow> <gray>cleared <aqua>" + allTimeBestIslands
                    + " islands</aqua>! <green>(+$" + recordBonusPay + ")"));
            }
        }

        if (!run.solo && activeRace != null && run.cleared >= raceTargetIslands) {
            payPlayer(p, raceWinPay);
            Bukkit.broadcast(MM.deserialize("<gold><bold>★ SKY GAUNTLET RACE WINNER: </bold></gold><green>"
                + p.getName() + "</green> <gray>cleared " + raceTargetIslands + " islands and won <gold>$" + raceWinPay + "</gold>!"));
            for (UUID uid : new ArrayList<>(activeRace.runs.keySet())) {
                Player rp = Bukkit.getPlayer(uid);
                if (rp != null) {
                    rp.playSound(rp.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 1.0f, 1.0f);
                    leavePlayer(rp, true);
                }
            }
            activeRace = null;
            return;
        }

        PlacedModule justCleared = run.placed.get(run.currentIdx);
        run.lastCheckpoint = new Location(world, justCleared.cpX + 0.5, justCleared.cpY + 1.1, justCleared.cpZ + 0.5, 0f, 0f);
        run.currentIdx++;

        if (run.currentIdx >= 2) clearPlacedModule(run.placed.get(run.currentIdx - 2));

        int nextSeqIdx = run.placed.size();
        ModuleDef nextDef = (run.sharedSequence != null && nextSeqIdx < run.sharedSequence.size())
            ? run.sharedSequence.get(nextSeqIdx)
            : pickModuleForIndex(nextSeqIdx, run.recentIds);
        appendNextModule(run, nextDef);

        PlacedModule nowCurrent = run.placed.get(run.currentIdx);
        p.sendActionBar(MM.deserialize("<aqua><bold>" + nowCurrent.def.name + "</bold> <dark_gray>• <yellow>" + nowCurrent.def.hint));

        if (run.bossBar != null) {
            float prog = run.solo
                ? Math.min(1.0f, (run.cleared % 5) / 5.0f)
                : Math.min(1.0f, (float) run.cleared / raceTargetIslands);
            String hearts = run.solo ? " <dark_gray>• <red>" + "❤".repeat(Math.max(0, run.lives)) : "";
            run.bossBar.name(MM.deserialize("<aqua><bold>Island " + (run.cleared + 1) + "</bold> <dark_gray>• "
                + tierName(newTier) + hearts + " <dark_gray>• <green>+$" + (run.cleared * perIslandPay)));
            run.bossBar.progress(prog);
        }
    }

    private void handleFall(Player p, Run run) {
        p.setFallDistance(0f);
        run.lives--;
        if (run.lives > 0) {
            p.teleport(run.lastCheckpoint);
            p.playSound(p.getLocation(), Sound.ENTITY_ENDERMAN_TELEPORT, 1.0f, 0.7f);
            p.sendMessage(MM.deserialize("<red>You fell into the void! <yellow>" + run.lives + " lives remaining."));
        } else {
            p.sendMessage(MM.deserialize("<red><bold>RUN OVER!</bold> <gray>You cleared <aqua>" + run.cleared
                + " islands</aqua> and earned <green>$" + (run.cleared * perIslandPay) + "</green>!"));
            p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 1.0f, 0.8f);
            leavePlayer(p, true);
        }
    }

    private void processCrumbling(long now) {
        Iterator<Map.Entry<Location, Long>> it = crumblingBlocks.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Location, Long> e = it.next();
            long remaining = e.getValue() - now;
            Block b = e.getKey().getBlock();
            if (remaining <= 0) {
                b.setType(Material.AIR, false);
                world.spawnParticle(Particle.BLOCK, e.getKey().clone().add(0.5, 0.5, 0.5), 6, 0.2, 0.2, 0.2, Material.DEEPSLATE.createBlockData());
                it.remove();
            } else if (remaining < 450 && b.getType() != Material.RED_STAINED_GLASS) {
                b.setType(Material.RED_STAINED_GLASS, false);
            } else if (remaining < 900 && b.getType() != Material.CRACKED_DEEPSLATE_BRICKS && b.getType() != Material.RED_STAINED_GLASS) {
                b.setType(Material.CRACKED_DEEPSLATE_BRICKS, false);
            }
        }
    }

    private void payPlayer(Player p, int amount) {
        if (amount <= 0) return;
        Scoreboard sb = Bukkit.getScoreboardManager().getMainScoreboard();
        Objective obj = sb.getObjective(moneyObjective);
        if (obj != null) {
            var score = obj.getScore(p.getName());
            score.setScore(score.getScore() + amount);
        }
    }

    // =========================================================================
    // PROTECTION EVENTS
    // =========================================================================

    @EventHandler
    public void onDamage(EntityDamageEvent e) {
        if (e.getEntity() instanceof Player p && p.getWorld().equals(world)) {
            if (e.getCause() == EntityDamageEvent.DamageCause.FALL) e.setCancelled(true);
        }
    }

    @EventHandler
    public void onHunger(FoodLevelChangeEvent e) {
        if (e.getEntity() instanceof Player p && p.getWorld().equals(world)) {
            e.setCancelled(true);
            p.setFoodLevel(20);
        }
    }

    @EventHandler
    public void onBreak(BlockBreakEvent e) {
        if (e.getPlayer().getWorld().equals(world)
            && !e.getPlayer().hasPermission("skygauntlet.admin")
            && !e.getPlayer().hasPermission("creepergames.admin")) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onPlace(BlockPlaceEvent e) {
        if (e.getPlayer().getWorld().equals(world)
            && !e.getPlayer().hasPermission("skygauntlet.admin")
            && !e.getPlayer().hasPermission("creepergames.admin")) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        if (e.getPlayer().getScoreboardTags().contains(PLAYING_TAG)) {
            leavePlayer(e.getPlayer(), false);
        }
    }

    // =========================================================================
    // DATA CLASSES, VOID GENERATOR & SPONGE SCHEMATIC v2 LOADER
    // =========================================================================

    private enum Hazard { SWEEPER, METEOR, PHASING, WIND, BULLSEYE }

    private record ModuleDef(
        String id, String name, int tier, int entryY, int exitY, int length,
        boolean crumble, String hint, Set<Hazard> hazards
    ) {}

    private record MeteorStrike(Location loc, Material originalMat, long impactAt, UUID targetPlayer) {}

    private static class PlacedModule {
        final ModuleDef def;
        final int originX, originY, originZ;
        final int cpX, cpY, cpZ;
        final int w, h, l;
        final List<Location> phaseA = new ArrayList<>();
        final List<Location> phaseB = new ArrayList<>();
        PlacedModule(ModuleDef def, int ox, int oy, int oz, int cx, int cy, int cz, int w, int h, int l) {
            this.def = def; this.originX = ox; this.originY = oy; this.originZ = oz;
            this.cpX = cx; this.cpY = cy; this.cpZ = cz; this.w = w; this.h = h; this.l = l;
        }
    }

    private static class Run {
        final UUID playerId;
        final int laneX;
        final boolean solo;
        final List<ModuleDef> sharedSequence;
        final Deque<String> recentIds = new ArrayDeque<>();
        int lives;
        int cleared = 0;
        int currentIdx = 0;
        boolean beatRecordThisRun = false;
        Location lastCheckpoint;
        BossBar bossBar;
        final List<PlacedModule> placed = new ArrayList<>();

        Run(UUID uid, int laneX, boolean solo, int lives, List<ModuleDef> seq) {
            this.playerId = uid; this.laneX = laneX; this.solo = solo;
            this.lives = lives; this.sharedSequence = seq;
        }
    }

    private static class RaceMatch {
        final List<ModuleDef> sequence;
        final Map<UUID, Run> runs = new HashMap<>();
        RaceMatch(List<ModuleDef> seq) { this.sequence = seq; }
    }

    public static class VoidGen extends ChunkGenerator {
        @Override public boolean shouldGenerateNoise() { return false; }
        @Override public boolean shouldGenerateSurface() { return false; }
        @Override public boolean shouldGenerateCaves() { return false; }
        @Override public boolean shouldGenerateDecorations() { return false; }
        @Override public boolean shouldGenerateMobs() { return false; }
        @Override public boolean shouldGenerateStructures() { return false; }
    }

    private static class SpongeSchem {
        final int width, height, length;
        final BlockData[] palette;
        final int[] blocks;

        SpongeSchem(int w, int h, int l, BlockData[] palette, int[] blocks) {
            this.width = w; this.height = h; this.length = l;
            this.palette = palette; this.blocks = blocks;
        }

        void paste(World world, int ox, int oy, int oz) {
            int idx = 0;
            for (int y = 0; y < height; y++) {
                for (int z = 0; z < length; z++) {
                    for (int x = 0; x < width; x++) {
                        int pid = blocks[idx++];
                        if (pid > 0 && pid < palette.length && palette[pid] != null) {
                            world.getBlockAt(ox + x, oy + y, oz + z).setBlockData(palette[pid], false);
                        }
                    }
                }
            }
        }

        @SuppressWarnings("unchecked")
        static SpongeSchem load(File file) throws IOException {
            try (DataInputStream in = new DataInputStream(new GZIPInputStream(new FileInputStream(file)))) {
                if (in.readByte() != 10) throw new IOException("Not an NBT compound");
                readStr(in);
                Map<String, Object> root = readCompound(in);
                int w = ((Number) root.get("Width")).intValue();
                int h = ((Number) root.get("Height")).intValue();
                int l = ((Number) root.get("Length")).intValue();
                Map<String, Object> palMap = (Map<String, Object>) root.get("Palette");
                int maxId = 0;
                for (Object v : palMap.values()) maxId = Math.max(maxId, ((Number) v).intValue());
                BlockData[] pal = new BlockData[maxId + 1];
                for (Map.Entry<String, Object> e : palMap.entrySet()) {
                    int id = ((Number) e.getValue()).intValue();
                    try { pal[id] = Bukkit.createBlockData(e.getKey()); }
                    catch (IllegalArgumentException ex) { pal[id] = Material.STONE.createBlockData(); }
                }
                byte[] raw = (byte[]) root.get("BlockData");
                int[] decoded = new int[w * h * l];
                int pos = 0, out = 0;
                while (pos < raw.length && out < decoded.length) {
                    int val = 0, shift = 0;
                    while (true) {
                        byte b = raw[pos++];
                        val |= (b & 0x7F) << shift;
                        if ((b & 0x80) == 0) break;
                        shift += 7;
                    }
                    decoded[out++] = val;
                }
                return new SpongeSchem(w, h, l, pal, decoded);
            }
        }

        private static String readStr(DataInputStream in) throws IOException {
            byte[] b = new byte[in.readUnsignedShort()];
            in.readFully(b);
            return new String(b, StandardCharsets.UTF_8);
        }

        private static Map<String, Object> readCompound(DataInputStream in) throws IOException {
            Map<String, Object> map = new HashMap<>();
            while (true) {
                byte type = in.readByte();
                if (type == 0) break;
                map.put(readStr(in), readTag(in, type));
            }
            return map;
        }

        private static Object readTag(DataInputStream in, byte type) throws IOException {
            return switch (type) {
                case 1 -> in.readByte();
                case 2 -> in.readShort();
                case 3 -> in.readInt();
                case 4 -> in.readLong();
                case 5 -> in.readFloat();
                case 6 -> in.readDouble();
                case 7 -> { byte[] a = new byte[in.readInt()]; in.readFully(a); yield a; }
                case 8 -> readStr(in);
                case 9 -> {
                    byte elem = in.readByte();
                    int len = in.readInt();
                    List<Object> list = new ArrayList<>(len);
                    for (int i = 0; i < len; i++) list.add(readTag(in, elem));
                    yield list;
                }
                case 10 -> readCompound(in);
                case 11 -> {
                    int len = in.readInt();
                    int[] arr = new int[len];
                    for (int i = 0; i < len; i++) arr[i] = in.readInt();
                    yield arr;
                }
                case 12 -> {
                    int len = in.readInt();
                    long[] arr = new long[len];
                    for (int i = 0; i < len; i++) arr[i] = in.readLong();
                    yield arr;
                }
                default -> throw new IOException("Unknown NBT tag type: " + type);
            };
        }
    }
}
