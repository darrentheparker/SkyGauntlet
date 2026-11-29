package net.creepercity.skygauntlet;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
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
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.inventory.ItemStack;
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
 * SkyGauntlet - Procedural Single & Multiplayer Void Parkour Gauntlet for CreeperGames.
 * Integrates seamlessly with CreeperCore via the shared `gbank` scoreboard objective
 * and `sg_in` playing-tag (inventory save/restore, /join, /leave, /games menu).
 *
 * Loads real Sponge Schematic v2 (.schem) parkour modules from:
 *   plugins/CreeperGames/skygauntlet/modules/
 */
public class SkyGauntlet implements Listener, CommandExecutor, TabCompleter {

    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final String PLAYING_TAG = "sg_in";
    private static final int LANE_SPACING = 28;
    private static final int START_Y = 100;
    private static final int START_Z = 40;
    private static final int LOBBY_Y = 121;
    private static final int PRELOAD_AHEAD = 3;

    private final JavaPlugin plugin;
    private World world;
    private String worldName = "skygauntlet";
    private String moneyObjective = "gbank";
    private int perIslandPay = 25;
    private int tierBonusPay = 150;
    private int raceWinPay = 500;
    private int recordBonusPay = 250;
    private int soloLives = 3;
    private int raceTargetIslands = 15;
    private int raceCountdownSeconds = 12;

    private final List<ModuleDef> modules = new ArrayList<>();
    private final Map<String, SpongeSchem> schemCache = new HashMap<>();

    // Active solo runs (player UUID -> Run)
    private final Map<UUID, Run> soloRuns = new HashMap<>();
    private int nextSoloLane = 10;

    // Multiplayer Race lobby & active race
    private final List<UUID> raceQueue = new ArrayList<>();
    private RaceMatch activeRace = null;
    private int raceCountdown = -1;

    // Crumbling blocks & temporary wool blocks placed by players
    private final Map<Location, Long> crumblingBlocks = new ConcurrentHashMap<>();
    private final Map<Location, Long> tempPlacedBlocks = new ConcurrentHashMap<>();
    private final Map<UUID, Long> padCooldown = new HashMap<>();

    // High-score persistence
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

    // =========================================================================
    // CONFIG, RECORDS & WORLD SETUP
    // =========================================================================

    public void loadConfig() {
        ConfigurationSection sec = plugin.getConfig().getConfigurationSection("skygauntlet");
        if (sec != null) {
            worldName = sec.getString("world", "skygauntlet");
            moneyObjective = sec.getString("payout.objective", "gbank");
            perIslandPay = sec.getInt("payout.per-island", 25);
            tierBonusPay = sec.getInt("payout.tier-bonus", 150);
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
            "skygauntlet/modules/t1_sky_garden_bounce.schem",
            "skygauntlet/modules/t1_speed_zigzag.schem",
            "skygauntlet/modules/t2_wind_spire.schem",
            "skygauntlet/modules/t2_glacier_drift.schem",
            "skygauntlet/modules/t3_honey_wallrun.schem",
            "skygauntlet/modules/t3_ender_pearl_rift.schem",
            "skygauntlet/modules/t4_clutch_bridge.schem",
            "skygauntlet/modules/t4_obsidian_overdrive.schem"
        };
        for (String res : defaults) {
            File out = new File(plugin.getDataFolder(), res);
            if (!out.exists() && plugin.getResource(res) != null) {
                plugin.saveResource(res, false);
            }
        }
    }

    private void loadModules() {
        modules.clear();
        schemCache.clear();
        // Register the 8 curated progressive modules (loaded from .schem files!)
        registerModule("t1_sky_garden_bounce", "Sky Garden Bounce", 1, 3, 4, 20, false,
            "Hit the Slime Pad to soar through the Sky Arch!");
        registerModule("t1_speed_zigzag", "Sunlit Speed Zigzag", 1, 3, 3, 20, false,
            "Chain the Gold Speed Pads across the sandstone pillars!");
        registerModule("t2_wind_spire", "Wind Spire Leap", 2, 3, 6, 20, true,
            "Use your Wind Charges to launch up the Copper Spires!",
            new ToolGrant(Material.WIND_CHARGE, 3));
        registerModule("t2_glacier_drift", "Glacier Ice Drift", 2, 3, 3, 20, true,
            "Carry your momentum across the Blue Ice S-Curve!");
        registerModule("t3_honey_wallrun", "Honey Wall-Run", 3, 3, 4, 20, true,
            "Hug the Honey Walls to slow your fall & bounce across!",
            new ToolGrant(Material.WIND_CHARGE, 2));
        registerModule("t3_ender_pearl_rift", "Ender Pearl Rift", 3, 3, 5, 20, true,
            "Thread an Ender Pearl through the Amethyst Ring!",
            new ToolGrant(Material.ENDER_PEARL, 2));
        registerModule("t4_clutch_bridge", "Clutch Bridge Chasm", 4, 3, 4, 20, true,
            "Clutch-bridge across the void with your 6 Wool blocks!",
            new ToolGrant(Material.LIME_WOOL, 6), new ToolGrant(Material.WIND_CHARGE, 1));
        registerModule("t4_obsidian_overdrive", "Obsidian Overdrive", 4, 3, 6, 20, true,
            "Full Overdrive! Speed + Slime + Wind Charge + Pearl!",
            new ToolGrant(Material.WIND_CHARGE, 2), new ToolGrant(Material.ENDER_PEARL, 1));

        plugin.getLogger().info("[SkyGauntlet] Loaded " + schemCache.size() + " parkour module schematics.");
    }

    private void registerModule(String id, String name, int tier, int entryY, int exitY, int length,
                                boolean crumble, String hint, ToolGrant... tools) {
        File f = new File(plugin.getDataFolder(), "skygauntlet/modules/" + id + ".schem");
        if (!f.exists()) {
            plugin.getLogger().warning("[SkyGauntlet] Missing module schematic: " + f.getName());
            return;
        }
        try {
            SpongeSchem schem = SpongeSchem.load(f);
            schemCache.put(id, schem);
            modules.add(new ModuleDef(id, name, tier, entryY, exitY, length, crumble, hint, List.of(tools)));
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
        // Sleek 11x11 floating lobby pad centered at (0, 120, 0) -> spawn at (0.5, 121.0, 0.5)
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
    // COMMANDS (/skygauntlet [solo|join|race|leave|status])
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
            p.sendMessage(MM.deserialize("<aqua><bold>Sky Gauntlet</bold> <gray>• Record: <gold>"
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
        // Generate first 3 procedural modules immediately!
        for (int i = 0; i < PRELOAD_AHEAD; i++) {
            appendNextModule(run, pickModuleForIndex(i));
        }

        Location spawnLoc = new Location(world, laneX + 5.5, START_Y + 4.1, START_Z + 1.5, 0f, 0f);
        run.lastCheckpoint = spawnLoc.clone();
        p.teleport(spawnLoc);
        grantModuleTools(p, run.placed.get(0).def);

        p.showTitle(Title.title(
            MM.deserialize("<aqua><bold>SKY GAUNTLET"),
            MM.deserialize("<yellow>Solo Endless • <white>" + run.placed.get(0).def.hint),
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
        // Pre-roll a shared deterministic sequence of 25 modules so every racer faces identical obstacles!
        List<ModuleDef> sharedSeq = new ArrayList<>();
        for (int i = 0; i < raceTargetIslands + PRELOAD_AHEAD + 2; i++) {
            sharedSeq.add(pickModuleForIndex(i));
        }

        RaceMatch match = new RaceMatch(sharedSeq);
        activeRace = match;

        int laneNum = 0;
        for (UUID uid : new ArrayList<>(raceQueue)) {
            Player p = Bukkit.getPlayer(uid);
            if (p == null) continue;
            int laneX = -(++laneNum) * LANE_SPACING;  // Negative X lanes reserved for Race Mode
            Run run = new Run(uid, laneX, false, 1, sharedSeq);
            match.runs.put(uid, run);

            prepPlayerForRun(p, run);
            for (int i = 0; i < PRELOAD_AHEAD; i++) {
                appendNextModule(run, sharedSeq.get(i));
            }
            Location spawnLoc = new Location(world, laneX + 5.5, START_Y + 4.1, START_Z + 1.5, 0f, 0f);
            run.lastCheckpoint = spawnLoc.clone();
            p.teleport(spawnLoc);
            grantModuleTools(p, run.placed.get(0).def);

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
        p.setGameMode(GameMode.SURVIVAL);
        p.getInventory().clear();
        p.setHealth(20.0);
        p.setFoodLevel(20);
        p.setFallDistance(0f);
        for (PotionEffect pe : p.getActivePotionEffects()) p.removePotionEffect(pe.getType());

        run.bossBar = BossBar.bossBar(
            MM.deserialize("<aqua><bold>Sky Gauntlet</bold> <gray>• Island 1 • Tier 1"),
            0f, BossBar.Color.BLUE, BossBar.Overlay.PROGRESS
        );
        p.showBossBar(run.bossBar);
    }

    public void leavePlayer(Player p, boolean teleportSpawn) {
        UUID uid = p.getUniqueId();
        raceQueue.remove(uid);

        Run solo = soloRuns.remove(uid);
        if (solo != null) {
            cleanupRun(p, solo);
        }
        if (activeRace != null) {
            Run r = activeRace.runs.remove(uid);
            if (r != null) cleanupRun(p, r);
            if (activeRace.runs.isEmpty()) activeRace = null;
        }

        p.removeScoreboardTag(PLAYING_TAG);
        if (teleportSpawn) {
            // Let CreeperCore /spawn handle lobby return cleanly!
            Bukkit.dispatchCommand(p, "spawn");
        }
    }

    private void cleanupRun(Player p, Run run) {
        if (run.bossBar != null) p.hideBossBar(run.bossBar);
        p.getInventory().clear();
        for (PotionEffect pe : p.getActivePotionEffects()) p.removePotionEffect(pe.getType());
        // Clear pasted lane modules cleanly so the void stays spotless
        for (PlacedModule pm : run.placed) {
            clearPlacedModule(pm);
        }
        run.placed.clear();
    }

    // =========================================================================
    // PROCEDURAL MODULE GENERATION & SCHEMATIC PASTING
    // =========================================================================

    private ModuleDef pickModuleForIndex(int index) {
        int maxTier = tierForIndex(index);
        // Weight heavily toward the current unlocked tier for clear progressive ramp!
        List<ModuleDef> currentTier = new ArrayList<>();
        List<ModuleDef> allowed = new ArrayList<>();
        for (ModuleDef m : modules) {
            if (m.tier == maxTier) currentTier.add(m);
            if (m.tier <= maxTier) allowed.add(m);
        }
        if (!currentTier.isEmpty() && rng.nextDouble() < 0.72) {
            return currentTier.get(rng.nextInt(currentTier.size()));
        }
        return allowed.get(rng.nextInt(allowed.size()));
    }

    private int tierForIndex(int idx) {
        if (idx < 4) return 1;
        if (idx < 10) return 2;
        if (idx < 16) return 3;
        return 4;
    }

    private String tierName(int tier) {
        return switch (tier) {
            case 1 -> "<green>Sky Gardens";
            case 2 -> "<aqua>Wind Spires";
            case 3 -> "<light_purple>Honey & Pearl Canyon";
            default -> "<red>Obsidian Overdrive";
        };
    }

    private void appendNextModule(Run run, ModuleDef def) {
        SpongeSchem schem = schemCache.get(def.id);
        if (schem == null) return;

        int originX = run.laneX;
        int originY;
        int originZ;

        if (run.placed.isEmpty()) {
            originY = START_Y;
            originZ = START_Z;
        } else {
            PlacedModule prev = run.placed.get(run.placed.size() - 1);
            // Align new module's entryY seamlessly to previous module's exitY!
            int prevExitWorldY = prev.originY + prev.def.exitY;
            originY = prevExitWorldY - def.entryY;
            // Keep Y safely within build height
            if (originY > 200) originY = 140;
            if (originY < 45) originY = 80;
            originZ = prev.originZ + prev.def.length;
        }

        schem.paste(world, originX, originY, originZ);
        int cpX = originX + 5;
        int cpY = originY + def.exitY;
        int cpZ = originZ + def.length - 1;
        run.placed.add(new PlacedModule(def, originX, originY, originZ, cpX, cpY, cpZ, schem.width, schem.height, schem.length));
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

    private void grantModuleTools(Player p, ModuleDef def) {
        p.getInventory().clear();
        int slot = 0;
        for (ToolGrant tg : def.tools) {
            p.getInventory().setItem(slot++, new ItemStack(tg.mat, tg.amount));
        }
    }

    // =========================================================================
    // MAIN TICK LOOP (2 ticks = 10 Hz — Fast, responsive, super lightweight!)
    // =========================================================================

    private void startTickLoop() {
        mainTask = new BukkitRunnable() {
            int subTick = 0;

            @Override
            public void run() {
                subTick++;
                long now = System.currentTimeMillis();

                // 1. Race Lobby Countdown (every 10 sub-ticks = 1s)
                if (subTick % 10 == 0 && raceCountdown >= 0) {
                    if (raceQueue.isEmpty()) {
                        raceCountdown = -1;
                    } else if (raceCountdown == 0) {
                        launchRaceMatch();
                    } else {
                        for (UUID uid : raceQueue) {
                            Player qp = Bukkit.getPlayer(uid);
                            if (qp != null) {
                                qp.sendActionBar(MM.deserialize("<gold>Race starting in <yellow><bold>"
                                    + raceCountdown + "s</bold></yellow> <gray>(" + raceQueue.size() + " players)"));
                                if (raceCountdown <= 5) {
                                    qp.playSound(qp.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 0.8f, 1.2f);
                                }
                            }
                        }
                        raceCountdown--;
                    }
                }

                // 2. Process Active Solo Runs
                for (UUID uid : new ArrayList<>(soloRuns.keySet())) {
                    Run run = soloRuns.get(uid);
                    if (run != null) tickRun(run, now);
                }

                // 3. Process Active Multiplayer Race
                if (activeRace != null) {
                    for (UUID uid : new ArrayList<>(activeRace.runs.keySet())) {
                        Run run = activeRace.runs.get(uid);
                        if (run != null) tickRun(run, now);
                    }
                }

                // 4. Process Crumbling Trail Blocks & Temporary Wool Cleanup
                processCrumbling(now);
            }
        }.runTaskTimer(plugin, 2L, 2L);
    }

    private void tickRun(Run run, long now) {
        Player p = Bukkit.getPlayer(run.playerId);
        if (p == null || !p.isOnline()) return;

        Location loc = p.getLocation();
        if (run.currentIdx >= run.placed.size()) return;
        PlacedModule cur = run.placed.get(run.currentIdx);

        // A. Void Fall Check
        if (loc.getY() < cur.originY - 12) {
            handleFall(p, run);
            return;
        }

        // B. Interactive Floor Pads (Slime Launch, Gold Speed, Emerald Checkpoint)
        Block under = loc.clone().subtract(0, 0.25, 0).getBlock();
        Material underMat = under.getType();

        if (underMat == Material.SLIME_BLOCK) {
            if (now - padCooldown.getOrDefault(p.getUniqueId(), 0L) > 550) {
                padCooldown.put(p.getUniqueId(), now);
                Vector dir = loc.getDirection().setY(0).normalize();
                p.setVelocity(dir.multiply(0.95).setY(1.05));
                p.playSound(loc, Sound.ENTITY_SLIME_JUMP, 1.0f, 1.2f);
                world.spawnParticle(Particle.CLOUD, loc, 12, 0.4, 0.1, 0.4, 0.05);
            }
        } else if (underMat == Material.GOLD_BLOCK) {
            p.addPotionEffect(new PotionEffect(PotionEffectType.SPEED, 55, 1, false, false, true));
            if (now - padCooldown.getOrDefault(p.getUniqueId(), 0L) > 600) {
                padCooldown.put(p.getUniqueId(), now);
                p.playSound(loc, Sound.ENTITY_BREEZE_WIND_BURST, 0.6f, 1.6f);
                world.spawnParticle(Particle.ELECTRIC_SPARK, loc, 10, 0.3, 0.1, 0.3, 0.06);
            }
        } else if (underMat == Material.EMERALD_BLOCK) {
            // Check if player reached the current module's exit checkpoint!
            if (Math.abs(loc.getBlockX() - cur.cpX) <= 2 && Math.abs(loc.getBlockZ() - cur.cpZ) <= 2) {
                advanceIsland(p, run);
                return;
            }
        }

        // C. Crumbling Trail Mechanic (Tier 2+ modules collapse behind you!)
        if (cur.def.crumble && underMat != Material.AIR && underMat != Material.EMERALD_BLOCK
            && underMat != Material.SLIME_BLOCK && underMat != Material.GOLD_BLOCK
            && underMat != Material.SMOOTH_QUARTZ && underMat != Material.SEA_LANTERN) {
            Location bLoc = under.getLocation();
            if (!crumblingBlocks.containsKey(bLoc)) {
                long crumbleMs = Math.max(800L, 1900L - (run.cleared * 45L));
                crumblingBlocks.put(bLoc, now + crumbleMs);
            }
        }
    }

    private void advanceIsland(Player p, Run run) {
        run.cleared++;
        int oldTier = tierForIndex(run.cleared - 1);
        int newTier = tierForIndex(run.cleared);

        // Payout per island into CreeperCore's shared `gbank`!
        payPlayer(p, perIslandPay);
        p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1.0f, 1.2f + Math.min(0.6f, run.cleared * 0.03f));
        world.spawnParticle(Particle.HAPPY_VILLAGER, p.getLocation().add(0, 1, 0), 14, 0.5, 0.5, 0.5, 0.1);

        // Tier-Up Milestone Bonus!
        if (newTier > oldTier) {
            payPlayer(p, tierBonusPay);
            p.showTitle(Title.title(
                MM.deserialize(tierName(newTier)),
                MM.deserialize("<gold>TIER " + newTier + " UNLOCKED! <green>+$" + tierBonusPay),
                Title.Times.times(Duration.ofMillis(150), Duration.ofMillis(1600), Duration.ofMillis(300))
            ));
            p.playSound(p.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 0.8f, 1.2f);
        }

        // Check Solo All-Time Record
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

        // Check Multiplayer Race Victory!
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

        // Advance checkpoint & spawn next module ahead, clear old module behind
        PlacedModule justCleared = run.placed.get(run.currentIdx);
        run.lastCheckpoint = new Location(world, justCleared.cpX + 0.5, justCleared.cpY + 1.1, justCleared.cpZ + 0.5, 0f, 0f);
        run.currentIdx++;

        // Clear module 2 steps behind to keep world spotless
        if (run.currentIdx >= 2) {
            clearPlacedModule(run.placed.get(run.currentIdx - 2));
        }

        // Append next module at front of pipeline
        int nextSeqIdx = run.placed.size();
        ModuleDef nextDef = (run.sharedSequence != null && nextSeqIdx < run.sharedSequence.size())
            ? run.sharedSequence.get(nextSeqIdx)
            : pickModuleForIndex(nextSeqIdx);
        appendNextModule(run, nextDef);

        // Equip tools for the new current module + show hint!
        PlacedModule nowCurrent = run.placed.get(run.currentIdx);
        grantModuleTools(p, nowCurrent.def);
        p.sendActionBar(MM.deserialize("<aqua><bold>" + nowCurrent.def.name + "</bold> <dark_gray>• <yellow>" + nowCurrent.def.hint));

        // Update BossBar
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
            grantModuleTools(p, run.placed.get(run.currentIdx).def);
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
        Iterator<Map.Entry<Location, Long>> wit = tempPlacedBlocks.entrySet().iterator();
        while (wit.hasNext()) {
            Map.Entry<Location, Long> e = wit.next();
            if (now >= e.getValue()) {
                e.getKey().getBlock().setType(Material.AIR, false);
                wit.remove();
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
    // PROTECTION & GAMEPLAY EVENTS
    // =========================================================================

    @EventHandler
    public void onDamage(EntityDamageEvent e) {
        if (e.getEntity() instanceof Player p && p.getWorld().equals(world)) {
            if (e.getCause() == EntityDamageEvent.DamageCause.FALL) {
                e.setCancelled(true); // Smooth parkour flow—no fall damage!
            }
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
        if (e.getPlayer().getWorld().equals(world) && (!e.getPlayer().hasPermission("skygauntlet.admin") && !e.getPlayer().hasPermission("creepergames.admin"))) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onPlace(BlockPlaceEvent e) {
        if (e.getPlayer().getWorld().equals(world) && e.getPlayer().getScoreboardTags().contains(PLAYING_TAG)) {
            if (e.getBlockPlaced().getType() == Material.LIME_WOOL) {
                // Clutch-bridge wool vanishes cleanly after 6 seconds!
                tempPlacedBlocks.put(e.getBlockPlaced().getLocation(), System.currentTimeMillis() + 6000L);
            } else {
                e.setCancelled(true);
            }
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        if (e.getPlayer().getScoreboardTags().contains(PLAYING_TAG)) {
            leavePlayer(e.getPlayer(), false);
        }
    }

    // =========================================================================
    // DATA CLASSES & VOID GENERATOR
    // =========================================================================

    private record ToolGrant(Material mat, int amount) {}

    private record ModuleDef(
        String id, String name, int tier, int entryY, int exitY, int length,
        boolean crumble, String hint, List<ToolGrant> tools
    ) {}

    private static class PlacedModule {
        final ModuleDef def;
        final int originX, originY, originZ;
        final int cpX, cpY, cpZ;
        final int w, h, l;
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

    // =========================================================================
    // BUILT-IN PURE-JAVA SPONGE SCHEMATIC v2 (.schem) LOADER (Zero WorldEdit dep!)
    // =========================================================================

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
                byte rootType = in.readByte();
                if (rootType != 10) throw new IOException("Not an NBT compound");
                readStr(in); // root name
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
                    try {
                        pal[id] = Bukkit.createBlockData(e.getKey());
                    } catch (IllegalArgumentException ex) {
                        pal[id] = Material.STONE.createBlockData();
                    }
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
            int len = in.readUnsignedShort();
            byte[] b = new byte[len];
            in.readFully(b);
            return new String(b, StandardCharsets.UTF_8);
        }

        private static Map<String, Object> readCompound(DataInputStream in) throws IOException {
            Map<String, Object> map = new HashMap<>();
            while (true) {
                byte type = in.readByte();
                if (type == 0) break;
                String name = readStr(in);
                map.put(name, readTag(in, type));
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
