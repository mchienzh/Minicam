# Build and verification status — 2.0.0-dev

- Source package generated for Paper 1.21.11 / Java 21.
- Embedded PacketEvents dependency is pinned to 2.15.0 (not yet verified against a 1.21.11 server).
- YAML files and Java delimiter balance have been statically checked.
- A compiled JAR has NOT been produced or tested in this workspace: the available runtime is Java 21 and Gradle is not installed. Use the supplied GitHub Actions workflow (Temurin 21 + Gradle 9.2.1) to perform the actual dependency resolution and compile.
- Do not disable Paper's built-in Anti-Xray yet. The custom packet obfuscator still needs real-client testing for chunk load/unload, block updates, world changes, ViaVersion/Geyser paths, and server performance.
- The anti-cheat is a conservative packet heuristic foundation, not a full vanilla physics predictor and not equivalent to GrimAC. Automatic kick/ban are disabled by default; keep them disabled until a staging test confirms false-positive rates.
- Update: /sell, /worth and /ah (SellManager, AuctionManager, GuiHolder) were added and only syntax-checked with javac 21 (Paper API is not reachable here); they have NOT been compiled against Paper or tested in game.
- Update: Anti-Xray now compares block types instead of building Strings per block, forgets ores when the client unloads a chunk, and fails open (no masking) instead of clearing its cache at the tracking cap. Anti-cheat reach hits are only cancelled when clearly over the limit, attacks from pre-26.1 clients (Interact Entity) are covered, and lava/cobweb/honey/powder snow/bubble column/scaffolding/berry bush are exempt from the hover check. These edits have NOT been compiled (no javac/Gradle here); the CI build is the first real compile.
