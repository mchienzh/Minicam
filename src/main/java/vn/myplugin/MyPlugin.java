package vn.myplugin;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerLoginEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import com.github.retrooper.packetevents.PacketEvents;
import io.github.retrooper.packetevents.factory.spigot.SpigotPacketEventsBuilder;

public final class MyPlugin extends JavaPlugin implements Listener {
    private Connection database;
    private NamespacedKey menuItemKey;
    private final Map<UUID, Deque<Long>> breakTimes = new ConcurrentHashMap<>();
    private final Map<UUID, Map<Integer, ShopEntry>> shopSlots = new ConcurrentHashMap<>();
    private AntiXrayEngine antiXray;
    private PacketAntiCheat packetAntiCheat;
    private SellManager sellManager;
    private AuctionManager auctionManager;
    private boolean packetEventsReady;

    @Override
    public void onLoad() {
        try {
            PacketEvents.setAPI(SpigotPacketEventsBuilder.build(this));
            PacketEvents.getAPI().load();
            packetEventsReady = true;
        } catch (Throwable error) {
            getLogger().severe("Could not load the embedded packet engine: " + error.getMessage());
        }
    }

    @Override
    public void onEnable() {
        saveDefaultConfig();
        if (!packetEventsReady) {
            getLogger().severe("Embedded packet engine is unavailable; disabling MyPlugin to avoid incomplete protection.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        try {
            PacketEvents.getAPI().init();
            antiXray = new AntiXrayEngine(this);
            packetAntiCheat = new PacketAntiCheat(this);
            PacketEvents.getAPI().getEventManager().registerListener(antiXray);
            PacketEvents.getAPI().getEventManager().registerListener(packetAntiCheat);
        } catch (Throwable error) {
            getLogger().severe("Could not initialize packet engine: " + error.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        menuItemKey = new NamespacedKey(this, "menu_item");
        try {
            openDatabase();
        } catch (SQLException ex) {
            getLogger().severe("Cannot open economy database: " + ex.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        try {
            sellManager = new SellManager(this);
            auctionManager = new AuctionManager(this);
        } catch (SQLException ex) {
            getLogger().severe("Cannot initialize sell/auction tables: " + ex.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getPluginManager().registerEvents(sellManager, this);
        getServer().getPluginManager().registerEvents(auctionManager, this);
        for (String command : List.of("mp", "admin", "money", "pay", "shop", "sell", "worth", "ah")) {
            if (getCommand(command) != null) getCommand(command).setExecutor(this);
        }
        getLogger().info("MyPlugin enabled. Paper " + Bukkit.getBukkitVersion()
                + ", Java " + Runtime.version().feature());
    }

    @Override
    public void onDisable() {
        if (sellManager != null) sellManager.closeAll();
        if (packetEventsReady) {
            try { PacketEvents.getAPI().terminate(); }
            catch (Throwable error) { getLogger().warning("Packet engine shutdown warning: " + error.getMessage()); }
        }
        try {
            if (database != null && !database.isClosed()) database.close();
        } catch (SQLException ex) {
            getLogger().warning("Database close failed: " + ex.getMessage());
        }
    }

    private void openDatabase() throws SQLException {
        if (!getDataFolder().exists() && !getDataFolder().mkdirs()) {
            throw new SQLException("Could not create plugin data folder");
        }
        File db = new File(getDataFolder(), "economy.db");
        database = DriverManager.getConnection("jdbc:sqlite:" + db.getAbsolutePath());
        try (Statement st = database.createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS balances (uuid TEXT PRIMARY KEY, name TEXT NOT NULL, balance REAL NOT NULL)");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS bans (uuid TEXT PRIMARY KEY, name TEXT NOT NULL, expires_at INTEGER NOT NULL, reason TEXT NOT NULL, source TEXT NOT NULL)");
        }
    }

    synchronized double balance(UUID uuid, String name) throws SQLException {
        try (PreparedStatement ps = database.prepareStatement("SELECT balance FROM balances WHERE uuid=?")) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return rs.getDouble(1);
            }
        }
        double start = getConfig().getDouble("settings.economy.starting-balance", 100.0);
        setBalance(uuid, name, start);
        return start;
    }

    synchronized void setBalance(UUID uuid, String name, double amount) throws SQLException {
        try (PreparedStatement ps = database.prepareStatement(
                "INSERT INTO balances(uuid,name,balance) VALUES(?,?,?) ON CONFLICT(uuid) DO UPDATE SET name=excluded.name,balance=excluded.balance")) {
            ps.setString(1, uuid.toString());
            ps.setString(2, name);
            ps.setDouble(3, amount);
            ps.executeUpdate();
        }
    }

    private synchronized boolean transferBalance(Player from, Player to, double amount) throws SQLException {
        boolean oldAutoCommit = database.getAutoCommit();
        database.setAutoCommit(false);
        try {
            double fromBalance = balance(from.getUniqueId(), from.getName());
            if (fromBalance < amount) {
                database.rollback();
                return false;
            }
            double toBalance = balance(to.getUniqueId(), to.getName());
            double nextTo = toBalance + amount;
            if (!Double.isFinite(nextTo)) throw new SQLException("Balance overflow");
            setBalance(from.getUniqueId(), from.getName(), fromBalance - amount);
            setBalance(to.getUniqueId(), to.getName(), nextTo);
            database.commit();
            return true;
        } catch (SQLException | RuntimeException error) {
            database.rollback();
            if (error instanceof SQLException sql) throw sql;
            throw error;
        } finally {
            database.setAutoCommit(oldAutoCommit);
        }
    }

    Connection db() { return database; }

    @FunctionalInterface
    interface SqlWork { boolean run() throws SQLException; }

    /** Runs work in one transaction on the shared connection: commit if it returns true, roll back otherwise. */
    synchronized boolean transaction(SqlWork work) throws SQLException {
        boolean oldAutoCommit = database.getAutoCommit();
        database.setAutoCommit(false);
        try {
            if (work.run()) { database.commit(); return true; }
            database.rollback();
            return false;
        } catch (SQLException | RuntimeException error) {
            database.rollback();
            throw error;
        } finally {
            database.setAutoCommit(oldAutoCommit);
        }
    }

    String money(double amount) {
        return getConfig().getString("settings.economy.currency-symbol", "$")
                + String.format(Locale.US, "%,.2f", amount);
    }

    void msg(CommandSender sender, String message) {
        sender.sendMessage(ChatColor.translateAlternateColorCodes('&', "&8[&bMyPlugin&8] &r" + message));
    }

    private boolean admin(CommandSender sender) {
        if (sender.hasPermission("myplugin.admin")) return true;
        msg(sender, "&cBạn không có quyền sử dụng lệnh này.");
        return false;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String cmd = command.getName().toLowerCase(Locale.ROOT);
        try {
            switch (cmd) {
                case "admin" -> {
                    if (!(sender instanceof Player p)) { msg(sender, "&cLệnh này chỉ dành cho người chơi."); return true; }
                    if (!admin(p)) return true;
                    openAdmin(p);
                }
                case "shop" -> {
                    if (!(sender instanceof Player p)) { msg(sender, "&cLệnh này chỉ dành cho người chơi."); return true; }
                    if (!p.hasPermission("myplugin.menu")) return noPerm(p);
                    openShop(p);
                }
                case "sell" -> {
                    if (!(sender instanceof Player p)) { msg(sender, "&cLệnh này chỉ dành cho người chơi."); return true; }
                    if (!p.hasPermission("myplugin.sell")) return noPerm(p);
                    if (args.length == 1 && args[0].equalsIgnoreCase("history")) sellManager.showHistory(p);
                    else sellManager.openSell(p);
                }
                case "worth" -> {
                    if (!(sender instanceof Player p)) { msg(sender, "&cLệnh này chỉ dành cho người chơi."); return true; }
                    if (!p.hasPermission("myplugin.sell")) return noPerm(p);
                    sellManager.openWorth(p, 0);
                }
                case "ah" -> {
                    if (!(sender instanceof Player p)) { msg(sender, "&cLệnh này chỉ dành cho người chơi."); return true; }
                    if (!p.hasPermission("myplugin.ah")) return noPerm(p);
                    auctionManager.command(p, args);
                }
                case "money" -> {
                    if (!sender.hasPermission("myplugin.economy")) return noPerm(sender);
                    if (args.length == 0 && sender instanceof Player p) {
                        msg(sender, "&aSố dư: &e" + money(balance(p.getUniqueId(), p.getName())));
                    } else if (args.length == 1) {
                        OfflinePlayer target = Bukkit.getOfflinePlayer(args[0]);
                        String name = target.getName() == null ? args[0] : target.getName();
                        msg(sender, "&aSố dư của &e" + name + "&a: &e" + money(balance(target.getUniqueId(), name)));
                    } else msg(sender, "&cDùng: /money [player]");
                }
                case "pay" -> {
                    if (!(sender instanceof Player p)) { msg(sender, "&cLệnh này chỉ dành cho người chơi."); return true; }
                    if (!p.hasPermission("myplugin.economy")) return noPerm(p);
                    if (args.length != 2) { msg(p, "&cDùng: /pay <player> <amount>"); return true; }
                    Player target = Bukkit.getPlayerExact(args[0]);
                    if (target == null || target.equals(p)) { msg(p, "&cNgười chơi không hợp lệ hoặc đang offline."); return true; }
                    double amount = parseAmount(args[1]);
                    double max = getConfig().getDouble("settings.economy.max-pay-amount", 1_000_000);
                    if (amount <= 0 || amount > max) { msg(p, "&cSố tiền không hợp lệ."); return true; }
                    if (!transferBalance(p, target, amount)) { msg(p, "&cBạn không đủ tiền."); return true; }
                    msg(p, "&aĐã chuyển &e" + money(amount) + " &acho &e" + target.getName());
                    msg(target, "&aBạn nhận được &e" + money(amount) + " &atừ &e" + p.getName());
                }
                case "mp" -> {
                    if (args.length == 0 || args[0].equalsIgnoreCase("menu")) {
                        if (!(sender instanceof Player p)) { msg(sender, "&cLệnh này chỉ dành cho người chơi."); return true; }
                        if (!p.hasPermission("myplugin.menu")) return noPerm(p);
                        openAdmin(p);
                        return true;
                    }
                    String subcommand = args[0].toLowerCase(Locale.ROOT);
                    if (Set.of("set", "add", "take").contains(subcommand)) {
                        if (!sender.hasPermission("myplugin.economy.admin")) return noPerm(sender);
                    } else if (Set.of("kick", "ban", "unban").contains(subcommand)) {
                        if (!sender.hasPermission("myplugin.punish")) return noPerm(sender);
                    } else if (!admin(sender)) return true;
                    switch (subcommand) {
                        case "reload" -> {
                            reloadConfig();
                            if (antiXray != null) antiXray.reloadOreList();
                            if (packetAntiCheat != null) packetAntiCheat.reloadSettings();
                            if (sellManager != null) sellManager.reloadPrices();
                            msg(sender, "&aĐã tải lại config.yml.");
                        }
                        case "give" -> {
                            if (args.length != 2 || Bukkit.getPlayerExact(args[1]) == null) { msg(sender, "&cDùng: /mp give <player-online>"); return true; }
                            Player target = Bukkit.getPlayerExact(args[1]);
                            target.getInventory().addItem(createMenuItem());
                            msg(sender, "&aĐã trao vật phẩm menu cho " + target.getName());
                        }
                        case "set", "add", "take" -> {
                            if (!sender.hasPermission("myplugin.economy.admin")) return noPerm(sender);
                            if (args.length != 3) { msg(sender, "&cDùng: /mp <set|add|take> <player> <amount>"); return true; }
                            OfflinePlayer target = Bukkit.getOfflinePlayer(args[1]);
                            String name = target.getName() == null ? args[1] : target.getName();
                            double amount = parseAmount(args[2]);
                            if (amount < 0) { msg(sender, "&cSố tiền không hợp lệ."); return true; }
                            double old = balance(target.getUniqueId(), name);
                            double next = switch (args[0].toLowerCase(Locale.ROOT)) {
                                case "set" -> amount;
                                case "add" -> old + amount;
                                default -> Math.max(0, old - amount);
                            };
                            if (!Double.isFinite(next)) { msg(sender, "&cSố dư vượt giới hạn."); return true; }
                            setBalance(target.getUniqueId(), name, next);
                            msg(sender, "&aSố dư mới của &e" + name + "&a: &e" + money(next));
                        }
                        case "kick" -> {
                            if (!sender.hasPermission("myplugin.punish")) return noPerm(sender);
                            if (args.length < 2) { msg(sender, "&cDùng: /mp kick <player> [reason]"); return true; }
                            Player target = Bukkit.getPlayerExact(args[1]);
                            if (target == null) { msg(sender, "&cNgười chơi không online."); return true; }
                            String reason = args.length > 2 ? String.join(" ", Arrays.copyOfRange(args, 2, args.length)) : "Kicked by staff";
                            target.kickPlayer(ChatColor.RED + "Bạn đã bị kick: " + ChatColor.WHITE + reason);
                            msg(sender, "&aĐã kick " + target.getName());
                        }
                        case "ban" -> {
                            if (!sender.hasPermission("myplugin.punish")) return noPerm(sender);
                            if (args.length < 4) { msg(sender, "&cDùng: /mp ban <player> <10m|2h|1d|perm> <reason>"); return true; }
                            Player online = Bukkit.getPlayerExact(args[1]);
                            OfflinePlayer target = online != null ? online : Bukkit.getOfflinePlayer(args[1]);
                            long expiry = parseBanDuration(args[2]);
                            String reason = String.join(" ", Arrays.copyOfRange(args, 3, args.length));
                            putBan(target.getUniqueId(), args[1], expiry, reason, sender.getName());
                            if (online != null) online.kickPlayer(ChatColor.RED + "Bạn đã bị ban: " + ChatColor.WHITE + reason);
                            msg(sender, "&aĐã ban " + args[1] + (expiry == 0 ? " vĩnh viễn." : " đến " + new java.util.Date(expiry)));
                        }
                        case "unban" -> {
                            if (!sender.hasPermission("myplugin.punish")) return noPerm(sender);
                            if (args.length != 2) { msg(sender, "&cDùng: /mp unban <player>"); return true; }
                            OfflinePlayer target = Bukkit.getOfflinePlayer(args[1]);
                            try (PreparedStatement ps = database.prepareStatement("DELETE FROM bans WHERE uuid=? OR lower(name)=lower(?)")) {
                                ps.setString(1, target.getUniqueId().toString()); ps.setString(2, args[1]);
                                int count = ps.executeUpdate();
                                msg(sender, count > 0 ? "&aĐã gỡ ban " + args[1] : "&eKhông tìm thấy ban của " + args[1]);
                            }
                        }
                        case "ac" -> {
                            if (!sender.hasPermission("myplugin.admin")) return noPerm(sender);
                            if (args.length >= 2 && args[1].equalsIgnoreCase("clear") && args.length == 3) {
                                Player target = Bukkit.getPlayerExact(args[2]);
                                if (target == null) { msg(sender, "&cNgười chơi không online."); return true; }
                                packetAntiCheat.clearViolations(target.getUniqueId());
                                msg(sender, "&aĐã xóa VL của " + target.getName());
                            } else if (args.length >= 2 && args[1].equalsIgnoreCase("status")) {
                                msg(sender, "&bAnti-Cheat packet: &f" + getConfig().getBoolean("settings.anticheat.enabled", true)
                                        + " &7| Tự kick: " + getConfig().getBoolean("settings.anticheat.automatic-kick-enabled", false)
                                        + " | Tự ban: " + getConfig().getBoolean("settings.anticheat.automatic-ban-enabled", false));
                            } else msg(sender, "&cDùng: /mp ac status | /mp ac clear <player>");
                        }
                        case "xray" -> {
                            if (!sender.hasPermission("myplugin.admin")) return noPerm(sender);
                            msg(sender, "&bAnti-Xray packet: &f" + getConfig().getBoolean("settings.antixray.enabled", true)
                                    + " &7| Quặng: " + getConfig().getStringList("settings.antixray.ores").size()
                                    + " | Bán kính lộ quặng: " + getConfig().getDouble("settings.antixray.reveal-radius", 12.0));
                        }
                        default -> msg(sender, "&cLệnh: /mp menu, give, reload, set|add|take, kick, ban, unban, ac, xray");
                    }
                }
            }
        } catch (NumberFormatException | ArithmeticException ex) {
            msg(sender, "&cSố tiền hoặc thời hạn không hợp lệ.");
        } catch (SQLException ex) {
            getLogger().severe("Economy database error: " + ex.getMessage());
            msg(sender, "&cLỗi cơ sở dữ liệu. Hãy báo quản trị viên.");
        }
        return true;
    }

    boolean noPerm(CommandSender sender) {
        msg(sender, "&cBạn không có quyền.");
        return true;
    }

    private double parseAmount(String raw) {
        double value = Double.parseDouble(raw);
        if (!Double.isFinite(value)) throw new NumberFormatException();
        return value;
    }

    private ItemStack createMenuItem() {
        Material material = Material.matchMaterial(getConfig().getString("settings.menu-item.material", "COMPASS"));
        if (material == null || !material.isItem()) material = Material.COMPASS;
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(ChatColor.translateAlternateColorCodes('&',
                getConfig().getString("settings.menu-item.name", "&b&lMyPlugin Menu")));
        meta.getPersistentDataContainer().set(menuItemKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        try { balance(p.getUniqueId(), p.getName()); }
        catch (SQLException ex) { getLogger().warning("Could not initialize balance for " + p.getName()); }
        if (antiXray != null) antiXray.updateSnapshot(p);
        if (packetAntiCheat != null) packetAntiCheat.updateContext(p);
        if (getConfig().getBoolean("settings.menu-item.keep-on-join", true)) ensureCompass(p);
        else if (getConfig().getBoolean("settings.menu-item.give-on-first-join", true)
                && !p.hasPlayedBefore()) p.getInventory().addItem(createMenuItem());
    }

    boolean isMenuCompass(ItemStack item) {
        return item != null && item.hasItemMeta() && item.getItemMeta().getPersistentDataContainer()
                .has(menuItemKey, PersistentDataType.BYTE);
    }

    private void ensureCompass(Player p) {
        for (ItemStack item : p.getInventory().getContents()) if (isMenuCompass(item)) return;
        p.getInventory().addItem(createMenuItem());
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent event) {
        if (!getConfig().getBoolean("settings.menu-item.keep-on-join", true)) return;
        Bukkit.getScheduler().runTask(this, () -> {
            Player player = event.getPlayer();
            ensureCompass(player);
            if (packetAntiCheat != null) {
                packetAntiCheat.updateContext(player);
                packetAntiCheat.resetMovement(player.getUniqueId());
            }
            if (antiXray != null) antiXray.updateSnapshot(player);
        });
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        if (!getConfig().getBoolean("settings.menu-item.keep-on-join", true)) return;
        event.getDrops().removeIf(this::isMenuCompass);
    }

    @EventHandler
    public void onCompassDrop(PlayerDropItemEvent event) {
        if (isMenuCompass(event.getItemDrop().getItemStack())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void preventCompassStorage(org.bukkit.event.inventory.InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (event.getView().getTopInventory().getHolder(false) instanceof MenuHolder) return;
        boolean currentIsCompass = isMenuCompass(event.getCurrentItem());
        boolean cursorIsCompass = isMenuCompass(event.getCursor());
        boolean shiftMovingCompass = currentIsCompass
                && event.getAction() == org.bukkit.event.inventory.InventoryAction.MOVE_TO_OTHER_INVENTORY;
        boolean placingIntoContainer = cursorIsCompass
                && event.getClickedInventory() != null
                && event.getClickedInventory() != player.getInventory();
        int hotbar = event.getHotbarButton();
        boolean hotbarSwapWouldStoreCompass = hotbar >= 0 && hotbar < 9
                && isMenuCompass(player.getInventory().getItem(hotbar))
                && event.getClickedInventory() != null
                && event.getClickedInventory() != player.getInventory();
        if (shiftMovingCompass || placingIntoContainer || hotbarSwapWouldStoreCompass) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void preventCompassDrag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player)) return;
        if (event.getView().getTopInventory().getHolder(false) instanceof MenuHolder) return;
        if (!isMenuCompass(event.getOldCursor())) return;
        int topSize = event.getView().getTopInventory().getSize();
        if (event.getRawSlots().stream().anyMatch(slot -> slot < topSize)) event.setCancelled(true);
    }

    @EventHandler
    public void onMenuClose(InventoryCloseEvent event) {
        if (event.getInventory().getHolder(false) instanceof MenuHolder holder && holder.type.equals("shop")) {
            shopSlots.remove(event.getPlayer().getUniqueId());
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        shopSlots.remove(event.getPlayer().getUniqueId());
        if (antiXray != null) antiXray.removePlayer(event.getPlayer().getUniqueId());
        if (packetAntiCheat != null) packetAntiCheat.removePlayer(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onMove(PlayerMoveEvent event) {
        Player player = event.getPlayer();
        if (packetAntiCheat != null) packetAntiCheat.updateContext(player);
        if (antiXray != null && event.getTo() != null) {
            antiXray.updateSnapshot(player);
            if (event.getFrom().getBlockX() != event.getTo().getBlockX()
                    || event.getFrom().getBlockY() != event.getTo().getBlockY()
                    || event.getFrom().getBlockZ() != event.getTo().getBlockZ()
                    || event.getFrom().getYaw() != event.getTo().getYaw()
                    || event.getFrom().getPitch() != event.getTo().getPitch()) {
                antiXray.refreshNearby(player);
            }
        }
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        if (antiXray != null) antiXray.updateSnapshot(event.getPlayer());
        if (packetAntiCheat != null) {
            packetAntiCheat.updateContext(event.getPlayer());
            packetAntiCheat.resetMovement(event.getPlayer().getUniqueId());
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        if (packetAntiCheat != null) packetAntiCheat.resetMovement(event.getPlayer().getUniqueId());
        if (antiXray != null) {
            Bukkit.getScheduler().runTask(this, () -> antiXray.updateSnapshot(event.getPlayer()));
        }
    }

    @EventHandler
    public void onVelocity(PlayerVelocityEvent event) {
        if (packetAntiCheat != null) packetAntiCheat.grantVelocityGrace(event.getPlayer().getUniqueId(), 900L);
    }

    @EventHandler
    public void onLogin(PlayerLoginEvent event) {
        try {
            BanRecord ban = getBan(event.getPlayer().getUniqueId());
            if (ban == null) return;
            if (ban.expiresAt > 0 && ban.expiresAt <= System.currentTimeMillis()) {
                removeBan(event.getPlayer().getUniqueId());
                return;
            }
            String remaining = ban.expiresAt == 0 ? "Vĩnh viễn" : "Đến " + new java.util.Date(ban.expiresAt);
            event.disallow(PlayerLoginEvent.Result.KICK_BANNED,
                    ChatColor.RED + "Bạn đã bị ban trên server.\n" + ChatColor.YELLOW + "Lý do: " + ban.reason
                            + "\n" + ChatColor.GRAY + remaining);
        } catch (SQLException ex) {
            getLogger().severe("Could not check ban list: " + ex.getMessage());
            event.disallow(PlayerLoginEvent.Result.KICK_OTHER, "Không thể kiểm tra trạng thái ban. Hãy thử lại sau.");
        }
    }

    @EventHandler
    public void onMenuItem(PlayerInteractEvent event) {
        ItemStack item = event.getItem();
        if (item == null || !item.hasItemMeta()) return;
        if (item.getItemMeta().getPersistentDataContainer().has(menuItemKey, PersistentDataType.BYTE)) {
            event.setCancelled(true);
            if (!event.getPlayer().hasPermission("myplugin.menu")) {
                noPerm(event.getPlayer());
                return;
            }
            openAdmin(event.getPlayer());
        }
    }


    public void alertStaff(String message) {
        for (Player staff : Bukkit.getOnlinePlayers()) {
            if (staff.hasPermission("myplugin.alerts")) msg(staff, message);
        }
    }

    public void punishAuto(Player player, String check, boolean ban) {
        String reason = "MyPlugin Anti-Cheat: " + check;
        try {
            if (ban) {
                long duration = getConfig().getLong("settings.anticheat.automatic-ban-duration-ms", 1_800_000L);
                long expiry = duration <= 0 ? 0 : System.currentTimeMillis() + duration;
                putBan(player.getUniqueId(), player.getName(), expiry, reason, "MyPlugin Anti-Cheat");
            }
            player.kickPlayer(ChatColor.RED + (ban ? "Tự động ban" : "Tự động kick") + ": " + ChatColor.WHITE + reason);
        } catch (SQLException ex) {
            getLogger().severe("Auto-punishment database failure: " + ex.getMessage());
            player.kickPlayer(ChatColor.RED + "MyPlugin security check triggered: " + reason);
        }
    }

    private long parseBanDuration(String input) {
        if (input.equalsIgnoreCase("perm") || input.equalsIgnoreCase("permanent")) return 0L;
        if (input.length() < 2) throw new NumberFormatException();
        long amount = Long.parseLong(input.substring(0, input.length() - 1));
        if (amount <= 0) throw new NumberFormatException();
        long multiplier = switch (Character.toLowerCase(input.charAt(input.length() - 1))) {
            case 'm' -> 60_000L;
            case 'h' -> 3_600_000L;
            case 'd' -> 86_400_000L;
            case 'w' -> 604_800_000L;
            default -> throw new NumberFormatException();
        };
        return Math.addExact(System.currentTimeMillis(), Math.multiplyExact(amount, multiplier));
    }

    private synchronized void putBan(UUID uuid, String name, long expiresAt, String reason, String source) throws SQLException {
        try (PreparedStatement ps = database.prepareStatement(
                "INSERT INTO bans(uuid,name,expires_at,reason,source) VALUES(?,?,?,?,?) "
                        + "ON CONFLICT(uuid) DO UPDATE SET name=excluded.name,expires_at=excluded.expires_at,reason=excluded.reason,source=excluded.source")) {
            ps.setString(1, uuid.toString()); ps.setString(2, name); ps.setLong(3, expiresAt);
            ps.setString(4, reason); ps.setString(5, source); ps.executeUpdate();
        }
    }

    private synchronized BanRecord getBan(UUID uuid) throws SQLException {
        try (PreparedStatement ps = database.prepareStatement("SELECT expires_at,reason FROM bans WHERE uuid=?")) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new BanRecord(rs.getLong(1), rs.getString(2)) : null;
            }
        }
    }

    private synchronized void removeBan(UUID uuid) throws SQLException {
        try (PreparedStatement ps = database.prepareStatement("DELETE FROM bans WHERE uuid=?")) {
            ps.setString(1, uuid.toString()); ps.executeUpdate();
        }
    }

    private record BanRecord(long expiresAt, String reason) {}

    private static final class MenuHolder implements InventoryHolder {
        private final Inventory inventory;
        private final String type;
        MenuHolder(String type, int size, String title) {
            this.type = type;
            this.inventory = Bukkit.createInventory(this, size, ChatColor.translateAlternateColorCodes('&', title));
        }
        @Override public Inventory getInventory() { return inventory; }
    }

    private void openAdmin(Player p) {
        MenuHolder holder = new MenuHolder("admin", 27, "&8MyPlugin &7- Admin");
        holder.inventory.setItem(11, button(Material.GOLD_INGOT, "&6Economy", "&7Xem số dư của bạn"));
        holder.inventory.setItem(13, button(Material.CHEST, "&aShop", "&7Mở cửa hàng"));
        holder.inventory.setItem(15, button(Material.SHIELD, "&bProtection", "&7Spawn protection đang "
                + (getConfig().getBoolean("settings.protection.enabled", true) ? "bật" : "tắt")));
        p.openInventory(holder.inventory);
    }

    private void openShop(Player p) {
        MenuHolder holder = new MenuHolder("shop", 54, "&8MyPlugin &7- Shop");
        Map<Integer, ShopEntry> playerShop = new HashMap<>();
        shopSlots.put(p.getUniqueId(), playerShop);
        int slot = 0;
        var shopSection = getConfig().getConfigurationSection("settings.shop.items");
        if (shopSection == null) {
            holder.inventory.setItem(22, button(Material.BARRIER, "&cCửa hàng chưa được cấu hình"));
        }
        for (String key : shopSection == null ? Collections.<String>emptySet() : shopSection.getKeys(false)) {
            String path = "settings.shop.items." + key + ".";
            Material mat = Material.matchMaterial(getConfig().getString(path + "material", "STONE"));
            if (mat == null || !mat.isItem()) continue;
            int amount = Math.max(1, Math.min(512, getConfig().getInt(path + "amount", 1)));
            double price = getConfig().getDouble(path + "price", 1);
            if (!Double.isFinite(price) || price <= 0) continue;
            String name = getConfig().getString(path + "name", key);
            holder.inventory.setItem(slot, button(mat, name, "&7Số lượng: &f" + amount, "&7Giá: &e" + money(price), "&aNhấn để mua"));
            playerShop.put(slot, new ShopEntry(mat, amount, price, name));
            slot++;
            if (slot >= 45) break;
        }
        try {
            holder.inventory.setItem(49, button(Material.SUNFLOWER, "&eSố dư: " + money(balance(p.getUniqueId(), p.getName()))));
        } catch (SQLException ex) { holder.inventory.setItem(49, button(Material.BARRIER, "&cLỗi số dư")); }
        p.openInventory(holder.inventory);
    }

    private boolean canFit(Player player, Material material, int amount) {
        int remaining = amount;
        ItemStack template = new ItemStack(material);
        for (ItemStack stack : player.getInventory().getStorageContents()) {
            if (stack == null || stack.getType().isAir()) {
                remaining -= Math.min(template.getMaxStackSize(), player.getInventory().getMaxStackSize());
            } else if (stack.isSimilar(template) && stack.getAmount() < stack.getMaxStackSize()) {
                remaining -= stack.getMaxStackSize() - stack.getAmount();
            }
            if (remaining <= 0) return true;
        }
        return remaining <= 0;
    }

    ItemStack button(Material material, String name, String... lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(ChatColor.translateAlternateColorCodes('&', name));
        if (lore.length > 0) meta.setLore(Arrays.stream(lore)
                .map(line -> ChatColor.translateAlternateColorCodes('&', line)).toList());
        item.setItemMeta(meta);
        return item;
    }

    private record ShopEntry(Material material, int amount, double price, String name) {}

    @EventHandler
    public void onGuiClick(org.bukkit.event.inventory.InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof MenuHolder holder)) return;
        event.setCancelled(true);
        if (event.getClickedInventory() == null || event.getClickedInventory() != event.getView().getTopInventory()) return;
        if (!(event.getWhoClicked() instanceof Player p)) return;
        if (holder.type.equals("admin")) {
            if (event.getSlot() == 11) {
                try { msg(p, "&aSố dư: &e" + money(balance(p.getUniqueId(), p.getName()))); }
                catch (SQLException ex) { msg(p, "&cLỗi cơ sở dữ liệu."); }
            } else if (event.getSlot() == 13) Bukkit.getScheduler().runTask(this, () -> openShop(p));
            else if (event.getSlot() == 15) msg(p, "&bBảo vệ spawn: &f" + getConfig().getBoolean("settings.protection.enabled", true));
        } else if (holder.type.equals("shop")) {
            ShopEntry entry = shopSlots.getOrDefault(p.getUniqueId(), Collections.emptyMap()).get(event.getSlot());
            if (entry == null) return;
            try {
                double current = balance(p.getUniqueId(), p.getName());
                if (current < entry.price) { msg(p, "&cBạn không đủ tiền."); return; }
                if (!canFit(p, entry.material, entry.amount)) {
                    msg(p, "&cTúi đồ không đủ chỗ, chưa trừ tiền.");
                    return;
                }
                setBalance(p.getUniqueId(), p.getName(), current - entry.price);
                Map<Integer, ItemStack> leftovers = p.getInventory().addItem(new ItemStack(entry.material, entry.amount));
                if (!leftovers.isEmpty()) {
                    // Defensive rollback: remove any partial delivery, then restore the balance.
                    int delivered = entry.amount - leftovers.values().stream().mapToInt(ItemStack::getAmount).sum();
                    if (delivered > 0) p.getInventory().removeItem(new ItemStack(entry.material, delivered));
                    setBalance(p.getUniqueId(), p.getName(), current);
                    msg(p, "&cKhông thể giao vật phẩm, giao dịch đã hoàn tiền.");
                    return;
                }
                msg(p, "&aĐã mua " + entry.name + " với giá " + money(entry.price));
                Bukkit.getScheduler().runTask(this, () -> {
                    if (p.isOnline()) openShop(p);
                });
            } catch (SQLException ex) { msg(p, "&cLỗi cơ sở dữ liệu."); }
        }
    }

    @EventHandler
    public void onBreak(BlockBreakEvent event) {
        Player p = event.getPlayer();
        if (protectedSpawn(event.getBlock(), p)) {
            event.setCancelled(true);
            msg(p, "&cKhu vực spawn được bảo vệ.");
            return;
        }
        Bukkit.getScheduler().runTask(this, () -> { if (antiXray != null && p.isOnline()) antiXray.refreshNearby(p); });
        if (getConfig().getBoolean("settings.anti-abuse.enabled", true) && !p.hasPermission("myplugin.bypass")) {
            Deque<Long> times = breakTimes.computeIfAbsent(p.getUniqueId(), k -> new ArrayDeque<>());
            long now = System.currentTimeMillis();
            synchronized (times) {
                while (!times.isEmpty() && now - times.peekFirst() > 1000) times.removeFirst();
                times.addLast(now);
                int threshold = getConfig().getInt("settings.anti-abuse.block-break-alert-threshold-per-second", 12);
                if (times.size() == threshold) {
                    String alert = "&c[MyPlugin Anti-Abuse] &e" + p.getName() + " &7đã phá " + times.size() + " block trong 1 giây.";
                    for (Player staff : Bukkit.getOnlinePlayers()) if (staff.hasPermission("myplugin.alerts")) msg(staff, alert);
                }
            }
        }
    }

    @EventHandler
    public void onPlace(BlockPlaceEvent event) {
        if (protectedSpawn(event.getBlock(), event.getPlayer())) {
            event.setCancelled(true);
            msg(event.getPlayer(), "&cKhu vực spawn được bảo vệ.");
            return;
        }
        Player player = event.getPlayer();
        Bukkit.getScheduler().runTask(this, () -> { if (antiXray != null && player.isOnline()) antiXray.refreshNearby(player); });
    }

    @EventHandler(ignoreCancelled = true)
    public void onProtectedInteraction(PlayerInteractEvent event) {
        if (event.getClickedBlock() == null || isMenuCompass(event.getItem())) return;
        Player player = event.getPlayer();
        if (protectedSpawn(event.getClickedBlock(), player)
                && getConfig().getBoolean("settings.protection.protect-interactions", true)) {
            event.setCancelled(true);
            msg(player, "&cTương tác bị khóa trong khu vực spawn.");
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onSpawnFluidFlow(BlockFromToEvent event) {
        if (getConfig().getBoolean("settings.protection.enabled", true)
                && isInsideSpawn(event.getToBlock(), getConfig().getInt("settings.protection.spawn-radius", 16))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onSpawnFire(BlockBurnEvent event) {
        if (getConfig().getBoolean("settings.protection.enabled", true)
                && isInsideSpawn(event.getBlock(), getConfig().getInt("settings.protection.spawn-radius", 16))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onSpawnIgnite(BlockIgniteEvent event) {
        if (getConfig().getBoolean("settings.protection.enabled", true)
                && isInsideSpawn(event.getBlock(), getConfig().getInt("settings.protection.spawn-radius", 16))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        if (!getConfig().getBoolean("settings.protection.enabled", true)) return;
        int radius = getConfig().getInt("settings.protection.spawn-radius", 16);
        if (isInsideSpawn(event.getBlock(), radius)
                || event.getBlocks().stream().anyMatch(block -> isInsideSpawn(block, radius))) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        if (!getConfig().getBoolean("settings.protection.enabled", true)) return;
        int radius = getConfig().getInt("settings.protection.spawn-radius", 16);
        if (isInsideSpawn(event.getBlock(), radius)
                || event.getBlocks().stream().anyMatch(block -> isInsideSpawn(block, radius))) event.setCancelled(true);
    }

    private boolean isInsideSpawn(Block block, int radius) {
        if (radius <= 0) return false;
        World world = block.getWorld();
        return block.getLocation().distanceSquared(world.getSpawnLocation()) <= (double) radius * radius;
    }

    private boolean protectedSpawn(Block block, Player player) {
        if (!getConfig().getBoolean("settings.protection.enabled", true)
                || player.hasPermission("myplugin.bypass")) return false;
        int radius = getConfig().getInt("settings.protection.spawn-radius", 16);
        return isInsideSpawn(block, radius);
    }

    @EventHandler
    public void onEntityExplosion(EntityExplodeEvent event) {
        if (!getConfig().getBoolean("settings.protection.enabled", true)) return;
        int radius = getConfig().getInt("settings.protection.spawn-radius", 16);
        if (radius > 0) event.blockList().removeIf(b -> b.getLocation().distanceSquared(b.getWorld().getSpawnLocation()) <= (double) radius * radius);
    }

    @EventHandler
    public void onBlockExplosion(BlockExplodeEvent event) {
        if (!getConfig().getBoolean("settings.protection.enabled", true)) return;
        int radius = getConfig().getInt("settings.protection.spawn-radius", 16);
        if (radius > 0) event.blockList().removeIf(b -> b.getLocation().distanceSquared(b.getWorld().getSpawnLocation()) <= (double) radius * radius);
    }
}
