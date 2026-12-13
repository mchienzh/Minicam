# MyPlugin 2.0.0-dev

A single Paper plugin JAR containing the original economy/menu/shop features,
compass recovery, spawn protection, custom packet-level ore masking and
conservative packet anti-cheat heuristics.

## Target

- Paper 1.21.x (built against 1.21.11)
- Java 21
- Build with Gradle 9.2.1 and internet access

The `api-version` entry is `1.21`; the
project is compiled against Paper API `1.21.11-R0.1-SNAPSHOT`.

## Sell and auction house

- `/sell` opens a deposit GUI; confirm to sell any item that has a price, whatever its name, enchantments or damage (shulker boxes and bundles are sold together with their contents) at the prices in `settings.sell.prices`. `/sell history` shows your last 10 sales, `/worth` lists prices.
- `/ah` browses listings (click twice to buy), `/ah sell <price>` lists the item in your hand, `/ah items` shows your listings and expired/cancelled items to reclaim. Limits and duration are under `settings.auction`; permissions: `myplugin.sell`, `myplugin.ah`, `myplugin.ah.expanded`, `myplugin.ah.premium`.
- Both use the same SQLite balance as `/money` and `/pay`; no Vault needed.

## What is implemented

### Existing MyPlugin features

- `/mp menu`, `/admin`, `/shop`, `/money`, `/pay`
- SQLite economy persistence
- Admin commands: `/mp set`, `/mp add`, `/mp take`, `/mp kick`, `/mp ban`, `/mp unban`
- Compass menu item is reissued after death/respawn and is prevented from being dropped
- Spawn build protection, block interaction protection, explosion, fire, piston and basic grief protection
- Economy transfers use a single SQLite transaction to avoid partial/double transfers
- Shop checks storage capacity before charging the player
- Tagged menu compass cannot be dropped or shifted into container inventories
- Shop inventory is stored per player, not in one shared mutable slot map

### Custom Anti-Xray engine

- PacketEvents 2.15.0 is shaded and relocated inside the MyPlugin JAR. It is a protocol
  adapter, not a separate server plugin; no PacketEvents plugin installation is needed.
- MyPlugin rewrites outgoing `Chunk Data`, `Block Change`, and `Multi Block Change` packets.
- Configured ore states are masked with opaque host-like blocks in outgoing data.
- On the Bukkit thread, MyPlugin checks the real world and only reveals an ore block
  to that player when the block is within the configured radius and has direct line
  of sight. It remasks it when it is no longer visible.
- Ore tracking is per-player and indexed by chunk. Admins can bypass with
  `myplugin.antixray.bypass` (also bypassed by `myplugin.admin`).
- Default protected ores include coal, copper, iron, gold, redstone, lapis, diamond,
  emerald, nether gold, nether quartz and ancient debris, including deepslate and lit-redstone variants.

This is a custom packet obfuscation implementation, not a mathematical guarantee
against every client, seed-based mapper, external world leak, protocol exploit or
future Minecraft packet change. It needs live testing on the exact Paper build and
client versions before Paper's own protection is disabled.

### Custom packet anti-cheat

- Invalid/out-of-bounds movement packet detection
- Conservative horizontal movement-speed heuristic with sprint/potion allowance
- Air-hover heuristic
- Movement packet rate alert
- A conservative player-vs-player Reach guard based on a per-tick hitbox snapshot and ping allowance
- Attack-rate alert only; CPS alone never triggers an automatic punishment
- Violation levels decay over time; staff alerts are permission-gated
- Teleport reset and short knockback grace period
- `myplugin.anticheat.bypass` and `myplugin.admin` bypass checks. Creative,
  spectator, flying, gliding, vehicle, swimming, water and relevant movement
  potion states are exempted from movement checks.
- Automatic kick and ban thresholds are disabled by default.

**This is not yet GrimAC-equivalent.** This version does not contain a full
client-physics simulator, per-tick collision/prediction engine, latency rewind,
complete KillAura/Aim detection, robust multi-entity combat prediction, or validated checks for every movement
state. The Reach guard is conservative and only applies to player targets. Keep automatic punishment disabled until tested. The plugin must not be
advertised as detecting every cheat.

## Configuration

Edit `plugins/MyPlugin/config.yml`, then run `/mp reload`.

Important keys:

- `settings.antixray.enabled`
- `settings.antixray.reveal-radius` (default 12 blocks; visible ores only)
- `settings.antixray.fake-blocks` (coordinate-stable host-block choices; defaults to stone-like blocks)
- `settings.antixray.fake-block` (fallback when the list is empty)
- `settings.antixray.ores`
- `settings.anticheat.enabled`
- `settings.anticheat.alert-vl`
- `settings.anticheat.kick-vl` (default `0` = disabled)
- `settings.anticheat.ban-vl` (default `0` = disabled)
- `settings.anticheat.automatic-kick-enabled` (default `false`)
- `settings.anticheat.automatic-ban-enabled` (default `false`)

When upgrading an existing installation, back up the old config and add the new
`antixray` and `anticheat` sections if they are missing. `saveDefaultConfig()` does
not overwrite an existing config file.

## Permissions

- `myplugin.admin`: full admin menu/operations; default OP
- `myplugin.menu`: open menu; default true
- `myplugin.economy`: use money commands; default true
- `myplugin.economy.admin`: manage balances; default OP
- `myplugin.punish`: kick/ban/unban; default OP
- `myplugin.alerts`: receive staff alerts; default OP
- `myplugin.anticheat.bypass`: bypass packet anti-cheat; default OP
- `myplugin.antixray.bypass`: receive real ores without masking; default OP
- `myplugin.bypass`: bypass spawn protection and block-break alerts; default OP

## Build on GitHub Actions

1. Upload the contents of this folder to the `main` branch of your GitHub repository.
2. Open **Actions → Build MyPlugin → Run workflow**.
3. Download the `MyPlugin-2.0.0-dev` artifact.
4. The shaded plugin JAR is `build/libs/MyPlugin-2.0.0-dev.jar`.
5. Back up your server, upload the JAR to `plugins/`, and restart Paper.
6. Verify startup logs, `/plugins`, `/mp ac status`, and `/mp xray` before enabling any punishment thresholds.

The CI workflow compiles with Java 21. A successful artifact upload is not a substitute
for live server testing, and no claim of production readiness is made by this development
build. See `THIRD-PARTY-NOTICES.md` and `LICENSE` for embedded-library licensing.
