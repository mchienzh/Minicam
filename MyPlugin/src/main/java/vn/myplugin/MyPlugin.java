package vn.myplugin;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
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

public final class MyPlugin extends JavaPlugin implements Listener {
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();
    private Connection database;
    private NamespacedKey menuItemKey;
    private final Map<UUID, Deque<Long>> breakTimes = new ConcurrentHashMap<>();
    private final Map<Integer, ShopEntry> shopSlots = new HashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        menuItemKey = new NamespacedKey(this, "menu_item");
        try {
            openDatabase();
        } catch (SQLException ex) {
            getLogger().severe("Cannot open economy database: " + ex.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        getServer().getPluginManager().registerEvents(this, this);
        for (String command : List.of("mp", "admin", "money", "pay", "shop")) {
            if (getCommand(command) != null) getCommand(command).setExecutor(this);
        }
        getLogger().info("MyPlugin enabled. Paper " + Bukkit.getBukkitVersion()
                + ", Java " + Runtime.version().feature());
    }

    @Override
    public void onDisable() {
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
        }
    }

    private synchronized double balance(UUID uuid, String name) throws SQLException {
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

    private synchronized void setBalance(UUID uuid, String name, double amount) throws SQLException {
        try (PreparedStatement ps = database.prepareStatement(
                "INSERT INTO balances(uuid,name,balance) VALUES(?,?,?) ON CONFLICT(uuid) DO UPDATE SET name=excluded.name,balance=excluded.balance")) {
            ps.setString(1, uuid.toString());
            ps.setString(2, name);
            ps.setDouble(3, amount);
            ps.executeUpdate();
        }
    }

    private String money(double amount) {
        return getConfig().getString("settings.economy.currency-symbol", "$")
                + String.format(Locale.US, "%,.2f", amount);
    }

    private void msg(CommandSender sender, String message) {
        sender.sendMessage(LEGACY.deserialize("&8[&bMyPlugin&8] &r" + message));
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
                    double from = balance(p.getUniqueId(), p.getName());
                    if (from < amount) { msg(p, "&cBạn không đủ tiền."); return true; }
                    double to = balance(target.getUniqueId(), target.getName());
                    setBalance(p.getUniqueId(), p.getName(), from - amount);
                    setBalance(target.getUniqueId(), target.getName(), to + amount);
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
                    if (!admin(sender)) return true;
                    switch (args[0].toLowerCase(Locale.ROOT)) {
                        case "reload" -> { reloadConfig(); msg(sender, "&aĐã tải lại config.yml."); }
                        case "give" -> {
                            if (args.length != 2 || Bukkit.getPlayerExact(args[1]) == null) { msg(sender, "&cDùng: /mp give <player-online>"); return true; }
                            Player target = Bukkit.getPlayerExact(args[1]);
                            target.getInventory().addItem(createMenuItem());
                            msg(sender, "&aĐã trao vật phẩm menu cho " + target.getName());
                        }
                        case "set", "add", "take" -> {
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
                            setBalance(target.getUniqueId(), name, next);
                            msg(sender, "&aSố dư mới của &e" + name + "&a: &e" + money(next));
                        }
                        default -> msg(sender, "&cLệnh: /mp menu, /mp give, /mp reload, /mp set|add|take");
                    }
                }
            }
        } catch (NumberFormatException ex) {
            msg(sender, "&cSố tiền không hợp lệ.");
        } catch (SQLException ex) {
            getLogger().severe("Economy database error: " + ex.getMessage());
            msg(sender, "&cLỗi cơ sở dữ liệu. Hãy báo quản trị viên.");
        }
        return true;
    }

    private boolean noPerm(CommandSender sender) {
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
        meta.displayName(LEGACY.deserialize(getConfig().getString("settings.menu-item.name", "&b&lMyPlugin Menu")));
        meta.getPersistentDataContainer().set(menuItemKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        try { balance(p.getUniqueId(), p.getName()); }
        catch (SQLException ex) { getLogger().warning("Could not initialize balance for " + p.getName()); }
        if (getConfig().getBoolean("settings.menu-item.give-on-first-join", true)
                && !p.hasPlayedBefore()) p.getInventory().addItem(createMenuItem());
    }

    @EventHandler
    public void onMenuItem(PlayerInteractEvent event) {
        ItemStack item = event.getItem();
        if (item == null || !item.hasItemMeta()) return;
        if (item.getItemMeta().getPersistentDataContainer().has(menuItemKey, PersistentDataType.BYTE)) {
            event.setCancelled(true);
            openAdmin(event.getPlayer());
        }
    }

    private static final class MenuHolder implements InventoryHolder {
        private final Inventory inventory;
        private final String type;
        MenuHolder(String type, int size, String title) {
            this.type = type;
            this.inventory = Bukkit.createInventory(this, size, LEGACY.deserialize(title));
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
        shopSlots.clear();
        int slot = 0;
        for (String key : getConfig().getConfigurationSection("settings.shop.items").getKeys(false)) {
            String path = "settings.shop.items." + key + ".";
            Material mat = Material.matchMaterial(getConfig().getString(path + "material", "STONE"));
            if (mat == null || !mat.isItem()) continue;
            int amount = Math.max(1, getConfig().getInt(path + "amount", 1));
            double price = getConfig().getDouble(path + "price", 1);
            String name = getConfig().getString(path + "name", key);
            holder.inventory.setItem(slot, button(mat, name, "&7Số lượng: &f" + amount, "&7Giá: &e" + money(price), "&aNhấn để mua"));
            shopSlots.put(slot, new ShopEntry(mat, amount, price, name));
            slot++;
            if (slot >= 45) break;
        }
        try {
            holder.inventory.setItem(49, button(Material.SUNFLOWER, "&eSố dư: " + money(balance(p.getUniqueId(), p.getName()))));
        } catch (SQLException ex) { holder.inventory.setItem(49, button(Material.BARRIER, "&cLỗi số dư")); }
        p.openInventory(holder.inventory);
    }

    private ItemStack button(Material material, String name, String... lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(LEGACY.deserialize(name));
        if (lore.length > 0) meta.lore(Arrays.stream(lore).map(LEGACY::deserialize).toList());
        item.setItemMeta(meta);
        return item;
    }

    private record ShopEntry(Material material, int amount, double price, String name) {}

    @EventHandler
    public void onGuiClick(org.bukkit.event.inventory.InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof MenuHolder holder)) return;
        if (event.getClickedInventory() == null || event.getClickedInventory() != event.getView().getTopInventory()) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player p)) return;
        if (holder.type.equals("admin")) {
            if (event.getSlot() == 11) {
                try { msg(p, "&aSố dư: &e" + money(balance(p.getUniqueId(), p.getName()))); }
                catch (SQLException ex) { msg(p, "&cLỗi cơ sở dữ liệu."); }
            } else if (event.getSlot() == 13) openShop(p);
            else if (event.getSlot() == 15) msg(p, "&bBảo vệ spawn: &f" + getConfig().getBoolean("settings.protection.enabled", true));
        } else if (holder.type.equals("shop")) {
            ShopEntry entry = shopSlots.get(event.getSlot());
            if (entry == null) return;
            try {
                double current = balance(p.getUniqueId(), p.getName());
                if (current < entry.price) { msg(p, "&cBạn không đủ tiền."); return; }
                setBalance(p.getUniqueId(), p.getName(), current - entry.price);
                Map<Integer, ItemStack> leftovers = p.getInventory().addItem(new ItemStack(entry.material, entry.amount));
                if (!leftovers.isEmpty()) {
                    setBalance(p.getUniqueId(), p.getName(), current);
                    msg(p, "&cTúi đồ đầy, giao dịch đã hoàn tiền.");
                    return;
                }
                msg(p, "&aĐã mua " + entry.name + " với giá " + money(entry.price));
                openShop(p);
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
        }
    }

    private boolean protectedSpawn(Block block, Player player) {
        if (!getConfig().getBoolean("settings.protection.enabled", true)
                || player.hasPermission("myplugin.bypass")) return false;
        int radius = getConfig().getInt("settings.protection.spawn-radius", 16);
        if (radius <= 0) return false;
        World world = block.getWorld();
        if (world.getUID() == null) return false;
        return block.getLocation().distanceSquared(world.getSpawnLocation()) <= (double) radius * radius;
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
