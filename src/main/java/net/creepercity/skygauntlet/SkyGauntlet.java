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
 * SkyGauntlet v2.0.0 - Scenic Architectural Void Parkour for Creeper City.
 * - Distance-based automatic progression & seamless 4-module preload ahead.
 * - Instant walk-over Slime Launch Strips & Gold Speed Strips via PlayerMoveEvent (no jumping required!).
 * - 8 handcrafted 15x18x24 architectural parkour corridors with 100% verified Minecraft jump physics.
 * - Integrates with CreeperCore via `gbank` economy and `sg_in` playing tag.
 */
public class SkyGauntlet implements Listener, CommandExecutor, TabCompleter {

    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final String PLAYING_TAG = "sg_in";
    private static final int LANE_SPACING = 34;
    private static final int START_Y = 100;
    private static final int START_Z = 40;
    private static final int LOBBY_Y = 121;
    private static final int PRELOAD_AHEAD = 4;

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

    private final Map<UUID, Run> soloRuns = new HashMap<>();
    private int nextSoloLane = 10;

    private final List<UUID> raceQueue = new ArrayList<>();
    private RaceMatch activeRace = null;
    private int raceCountdown = -1;

    private final Map<Location, Long> crumblingBlocks = new ConcurrentHashMap<>();
    private final Map<UUID, Long> slimeCooldown = new HashMap<>();
    private final Map<UUID, Long> speedCooldown = new HashMap<>();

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
            "skygauntlet/modules/t1_sunlit_aqueduct.schem",
            "skygauntlet/modules/t1_hanging_gardens.schem",
            "skygauntlet/modules/t2_glacier_canyon.schem",
            "skygauntlet/modules/t2_copper_foundry.schem",
            "skygauntlet/modules/t3_ladder_ruins.schem",
            "skygauntlet/modules/t3_neo_sanctum.schem",
            "skygauntlet/modules/t4_honey_canyon.schem",
            "skygauntlet/modules/t4_obsidian_overdrive.schem"
        };
        for (String res : defaults) {
            if (plugin.getResource(res) != null) {
                plugin.saveResource(res, true); // Always refresh to v2 modules on update!
            }
        }
    }

    private void loadModules() {
        modules.clear();
        schemCache.clear();
        registerModule("t1_sunlit_aqueduct", "Sunlit Aqueduct", 1, 4, 4, 24, false,
            "Sprint across the aqueduct — Gold strips boost your speed!");
        registerModule("t1_hanging_gardens", "Hanging Gardens", 1, 4, 4, 24, false,
            "Run straight over the Slime Strip to soar across the garden!");
        registerModule("t2_glacier_canyon", "Glacier Canyon", 2, 4, 4, 24, true,
            "Carry your Blue Ice momentum across the canyon gaps!");
        registerModule("t2_copper_foundry", "Copper Sky Foundry", 2, 4, 4, 24, true,
            "Run over the Slime Strip to launch onto the high Copper Catwalk!");
        registerModule("t3_ladder_ruins", "Ancient Ladder Ruins", 3, 4, 4, 24, true,
            "Chain the Ladder Hops from pillar to pillar!");
        registerModule("t3_neo_sanctum", "Amethyst Neo Sanctum", 3, 4, 4, 24, true,
            "Neo-jump around the Amethyst Wall, then hit the Gold Speed Strip!");
        registerModule("t4_honey_canyon", "Honey Wall-Run Canyon", 4, 4, 4, 24, true,
            "Hug the Honey Walls to glide across the canyon!");
        registerModule("t4_obsidian_overdrive", "Obsidian Overdrive", 4, 4, 4, 24, true,
            "Full Overdrive! Chain Speed + Diagonal Jumps + Slime Launch!");

        plugin.getLogger().info("[SkyGauntlet v2] Loaded " + schemCache.size() + " scenic parkour modules.");
    }

    private void registerModule(String id, String name, int tier, int entryY, int exitY, int length,
                                boolean crumble, String hint) {
        File f = new File(plugin.getDataFolder(), "skygauntlet/modules/" + id + ".schem");
        if (!f.exists()) {
            plugin.getLogger().warning("[SkyGauntlet] Missing module schematic: " + f.getName());
            return;
        }
        try {
            SpongeSchem schem = SpongeSchem.load(f);
            schemCache.put(id, schem);
            modules.add(new ModuleDef(id, name, tier, entryY, exitY, length, crumble, hint));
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
            p.sendMessage(MM.deserialize("<aqua><bold>Sky Gauntlet v2</bold> <gray>• Record: <gold>"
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
            appendNextModule(run, pickModuleForIndex(i));
        }

        Location spawnLoc = new Location(world, laneX + 7.5, START_Y + 5.1, START_Z + 1.5, 0f, 0f);
        run.lastCheckpoint = spawnLoc.clone();
        p.teleport(spawnLoc);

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
            int laneX = -(++laneNum) * LANE_SPACING;
            Run run = new Run(uid, laneX, false, 1, sharedSeq);
            match.runs.put(uid, run);

            prepPlayerForRun(p, run);
            for (int i = 0; i < PRELOAD_AHEAD; i++) {
                appendNextModule(run, sharedSeq.get(i));
            }
            Location spawnLoc = new Location(world, laneX + 7.5, START_Y + 5.1, START_Z + 1.5, 0f, 0f);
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
            MM.deserialize("<aqua><bold>Island 1</bold> <dark_gray>• <green>Sky Gardens"),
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
        if (teleportSpawn) {
            Bukkit.dispatchCommand(p, "spawn");
        }
    }

    private void cleanupRun(Player p, Run run) {
        if (run.bossBar != null) p.hideBossBar(run.bossBar);
        p.getInventory().clear();
        for (PotionEffect pe : p.getActivePotionEffects()) p.removePotionEffect(pe.getType());
        for (PlacedModule pm : run.placed) clearPlacedModule(pm);
        run.placed.clear();
    }

    // =========================================================================
    // PROCEDURAL MODULE GENERATION
    // =========================================================================

    private ModuleDef pickModuleForIndex(int index) {
        int maxTier = tierForIndex(index);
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
        if (idx < 3) return 1;
        if (idx < 8) return 2;
        if (idx < 14) return 3;
        return 4;
    }

    private String tierName(int tier) {
        return switch (tier) {
            case 1 -> "<green>Sky Gardens";
            case 2 -> "<aqua>Glacier & Foundry";
            case 3 -> "<light_purple>Ruins & Neo Sanctum";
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
        int cpX = originX + 7;
        int cpY = originY + def.exitY;
        int cpZ = originZ + def.length - 2;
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

    // =========================================================================
    // INSTANT WALK-OVER PADS & DISTANCE PROGRESSION (PlayerMoveEvent)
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

        // 1. DISTANCE-BASED AUTOMATIC PROGRESSION (cross the glowing threshold at Z >= originZ + length - 3.2!)
        if (loc.getZ() >= cur.originZ + cur.l - 3.2 && loc.getY() >= cur.originY + 2.5) {
            advanceIsland(p, run);
            return;
        }

        // 2. INSTANT WALK-OVER SLIME & GOLD PADS (no jumping required!)
        Block b1 = loc.clone().subtract(0, 0.12, 0).getBlock();
        Block b2 = loc.clone().subtract(0, 0.45, 0).getBlock();
        Material m1 = b1.getType();
        Material m2 = b2.getType();

        if (m1 == Material.SLIME_BLOCK || m2 == Material.SLIME_BLOCK) {
            if (now - slimeCooldown.getOrDefault(p.getUniqueId(), 0L) > 550) {
                slimeCooldown.put(p.getUniqueId(), now);
                // Smooth, reliable forward-upward launch along +Z!
                Vector look = loc.getDirection().setY(0);
                if (look.lengthSquared() < 0.01) look = new Vector(0, 0, 1);
                look.normalize();
                double vx = look.getX() * 0.45;
                double vz = Math.max(0.72, look.getZ() * 0.92);
                p.setVelocity(new Vector(vx, 0.96, vz));
                p.playSound(loc, Sound.ENTITY_SLIME_JUMP, 1.0f, 1.25f);
                world.spawnParticle(Particle.CLOUD, loc, 14, 0.4, 0.1, 0.4, 0.05);
            }
        } else if (m1 == Material.GOLD_BLOCK || m2 == Material.GOLD_BLOCK) {
            p.addPotionEffect(new PotionEffect(PotionEffectType.SPEED, 65, 1, false, false, true));
            if (now - speedCooldown.getOrDefault(p.getUniqueId(), 0L) > 650) {
                speedCooldown.put(p.getUniqueId(), now);
                p.playSound(loc, Sound.ENTITY_BREEZE_WIND_BURST, 0.65f, 1.6f);
                world.spawnParticle(Particle.ELECTRIC_SPARK, loc, 12, 0.35, 0.1, 0.35, 0.06);
            }
        }

        // 3. CRUMBLING TRAIL (Tier 2+ — cracks behind you as you run!)
        if (cur.def.crumble && m1 != Material.AIR
            && m1 != Material.SLIME_BLOCK && m1 != Material.GOLD_BLOCK
            && m1 != Material.SEA_LANTERN && m1 != Material.SMOOTH_QUARTZ
            && m1 != Material.LADDER && m1 != Material.HONEY_BLOCK) {
            // Only crumble middle parkour blocks (never entry/exit bridges)
            int relZ = b1.getZ() - cur.originZ;
            if (relZ >= 4 && relZ <= cur.l - 5) {
                Location bLoc = b1.getLocation();
                if (!crumblingBlocks.containsKey(bLoc)) {
                    long crumbleMs = Math.max(850L, 1950L - (run.cleared * 45L));
                    crumblingBlocks.put(bLoc, now + crumbleMs);
                }
            }
        }
    }

    // =========================================================================
    // TICK LOOP (Void Fall, Race Countdown, Crumbling Cleanup)
    // =========================================================================

    private void startTickLoop() {
        mainTask = new BukkitRunnable() {
            int subTick = 0;

            @Override
            public void run() {
                subTick++;
                long now = System.currentTimeMillis();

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

                for (UUID uid : new ArrayList<>(soloRuns.keySet())) {
                    Run r = soloRuns.get(uid);
                    if (r != null) checkVoidFall(r);
                }
                if (activeRace != null) {
                    for (UUID uid : new ArrayList<>(activeRace.runs.keySet())) {
                        Run r = activeRace.runs.get(uid);
                        if (r != null) checkVoidFall(r);
                    }
                }

                processCrumbling(now);
            }
        }.runTaskTimer(plugin, 2L, 2L);
    }

    private void checkVoidFall(Run run) {
        Player p = Bukkit.getPlayer(run.playerId);
        if (p == null || !p.isOnline() || run.currentIdx >= run.placed.size()) return;
        PlacedModule cur = run.placed.get(run.currentIdx);
        if (p.getLocation().getY() < cur.originY - 8) {
            handleFall(p, run);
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

        if (run.currentIdx >= 2) {
            clearPlacedModule(run.placed.get(run.currentIdx - 2));
        }

        int nextSeqIdx = run.placed.size();
        ModuleDef nextDef = (run.sharedSequence != null && nextSeqIdx < run.sharedSequence.size())
            ? run.sharedSequence.get(nextSeqIdx)
            : pickModuleForIndex(nextSeqIdx);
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

    private record ModuleDef(
        String id, String name, int tier, int entryY, int exitY, int length,
        boolean crumble, String hint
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
