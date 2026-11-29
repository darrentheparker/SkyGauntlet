# SkyGauntlet — Auto-Build Paper 26.3 Plugin

This repository automatically compiles `SkyGauntlet-1.0.0.jar` using GitHub Actions (JDK 25 + Paper API 26.3).

## How to Get Your `.jar`
1. Unzip this folder and upload all files (including the hidden `.github` folder!) into a new GitHub repository.
2. Click the **Actions** tab at the top of your repository.
3. Click the latest **Build SkyGauntlet JAR** run (takes ~60 seconds).
4. Scroll down to **Artifacts** and click **SkyGauntlet-1.0.0.jar** to download your compiled plugin.
5. Drop `SkyGauntlet-1.0.0.jar` into your server's `/plugins/` folder right next to `CreeperGames` and `CreeperCore`.
6. Paste `creepercore_games_snippet.yml` into `plugins/CreeperCore/games.yml` and run `/creepercore reload`.
7. Paste `spawn_kiosk/sky_gauntlet_kiosk_5x5x2.schem` on your Spawn Island with WorldEdit (`//schem load sky_gauntlet_kiosk_5x5x2` -> `//paste -a`).
