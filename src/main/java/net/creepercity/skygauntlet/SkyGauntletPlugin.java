package net.creepercity.skygauntlet;

import org.bukkit.plugin.java.JavaPlugin;

public class SkyGauntletPlugin extends JavaPlugin {

    private SkyGauntlet skyGauntlet;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        if (getConfig().getBoolean("skygauntlet.enabled", true)) {
            skyGauntlet = new SkyGauntlet(this);
            getServer().getPluginManager().registerEvents(skyGauntlet, this);
            var cmd = getCommand("skygauntlet");
            if (cmd != null) {
                cmd.setExecutor(skyGauntlet);
                cmd.setTabCompleter(skyGauntlet);
            }
            getLogger().info("SkyGauntlet enabled and ready!");
        }
    }

    @Override
    public void onDisable() {
        if (skyGauntlet != null) {
            skyGauntlet.shutdown();
        }
    }
}
