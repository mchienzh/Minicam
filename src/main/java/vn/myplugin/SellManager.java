package vn.myplugin;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** /sell (deposit GUI), /worth (price list) and /sell history. */
final class SellManager implements Listener {
    private static final int DEPOSIT_SLOTS = 45;
    private static final int CONFIRM_SLOT = 49;
    private static final int PAGE = 45;
    private static final int HISTORY_KEEP = 200;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd/MM HH:mm").withZone(ZoneId.systemDefault());

    private final MyPlugin plugin;
    private final Map<Material, Double> prices = new TreeMap<>(Comparator.comparing(Material::name));

    private record Sale(double total, Map<Material, Integer> quantities, List<Integer> slots) {}

    SellManager(MyPlugin plugin) throws SQLException {
        this.plugin = plugin;
        try (Statement st = plugin.db().createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS sales (id INTEGER PRIMARY KEY AUTOINCREMENT, uuid TEXT NOT NULL, "
                    + "item TEXT NOT NULL, quantity INTEGER NOT NULL, total REAL NOT NULL, created INTEGER NOT NULL)");
        }
        reloadPrices();
    }

    void reloadPrices() {
        prices.clear();
        ConfigurationSection section = plugin.getConfig().getConfigurationSection("settings.sell.prices");
        if (section == null) return;
        for (String key : section.getKeys(false)) {
            Material material = Material.matchMaterial(key);
            double price = section.getDouble(key, 0);
            if (material == null || !material.isItem() || material.isAir() || !Double.isFinite(price) || price <= 0) {
                plugin.getLogger().warning("Ignoring invalid sell price entry: " + key);
                continue;
            }
            prices.put(material, price);
        }
    }

    /** Returns deposited items to their owners; called before the plugin shuts down. */
    void closeAll() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getOpenInventory().getTopInventory().getHolder(false) instanceof GuiHolder holder && holder.type.equals("sell")) {
                p.closeInventory();
            }
        }
    }

    // ---- /sell ----

    void openSell(Player p) {
        GuiHolder holder = new GuiHolder("sell", 54, "&8Bán vật phẩm");
        ItemStack filler = plugin.button(Material.GRAY_STAINED_GLASS_PANE, " ");
        for (int i = DEPOSIT_SLOTS; i < 54; i++) holder.getInventory().setItem(i, filler);
        updateConfirm(holder);
        p.openInventory(holder.getInventory());
    }

    /** Every stack whose material has a configured price is counted, whatever data it carries. */
    private Sale appraise(Inventory inv) {
        Map<Material, Integer> quantities = new TreeMap<>(Comparator.comparing(Material::name));
        List<Integer> slots = new ArrayList<>();
        double total = 0;
        for (int i = 0; i < DEPOSIT_SLOTS; i++) {
            ItemStack stack = inv.getItem(i);
            if (stack == null) continue;
            Double price = prices.get(stack.getType());
            if (price == null) continue;
            quantities.merge(stack.getType(), stack.getAmount(), Integer::sum);
            slots.add(i);
            total += price * stack.getAmount();
        }
        return new Sale(total, quantities, slots);
    }

    private void updateConfirm(GuiHolder holder) {
        Sale sale = appraise(holder.getInventory());
        int items = sale.quantities.values().stream().mapToInt(Integer::intValue).sum();
        holder.getInventory().setItem(CONFIRM_SLOT, plugin.button(Material.EMERALD, "&aBán tất cả",
                "&7Vật phẩm bán được: &f" + items, "&7Nhận được: &e" + plugin.money(sale.total), "&aNhấn để xác nhận"));
    }

    private void confirm(Player p, GuiHolder holder) {
        Inventory inv = holder.getInventory();
        Sale sale = appraise(inv);
        if (sale.slots.isEmpty()) { plugin.msg(p, "&cKhông có vật phẩm nào có thể bán."); return; }
        long now = System.currentTimeMillis();
        try {
            // Money and history commit together; the items are only removed after that succeeds.
            boolean ok = plugin.transaction(() -> {
                double next = plugin.balance(p.getUniqueId(), p.getName()) + sale.total;
                if (!Double.isFinite(next)) return false;
                plugin.setBalance(p.getUniqueId(), p.getName(), next);
                try (PreparedStatement ps = plugin.db().prepareStatement(
                        "INSERT INTO sales(uuid,item,quantity,total,created) VALUES(?,?,?,?,?)")) {
                    for (Map.Entry<Material, Integer> e : sale.quantities.entrySet()) {
                        ps.setString(1, p.getUniqueId().toString());
                        ps.setString(2, e.getKey().name());
                        ps.setInt(3, e.getValue());
                        ps.setDouble(4, prices.get(e.getKey()) * e.getValue());
                        ps.setLong(5, now);
                        ps.executeUpdate();
                    }
                }
                try (PreparedStatement ps = plugin.db().prepareStatement("DELETE FROM sales WHERE uuid=? AND id NOT IN "
                        + "(SELECT id FROM sales WHERE uuid=? ORDER BY id DESC LIMIT " + HISTORY_KEEP + ")")) {
                    ps.setString(1, p.getUniqueId().toString());
                    ps.setString(2, p.getUniqueId().toString());
                    ps.executeUpdate();
                }
                return true;
            });
            if (!ok) { plugin.msg(p, "&cKhông thể hoàn tất giao dịch."); return; }
        } catch (SQLException ex) {
            plugin.getLogger().severe("Sell database error: " + ex.getMessage());
            plugin.msg(p, "&cLỗi cơ sở dữ liệu. Hãy báo quản trị viên.");
            return;
        }
        for (int slot : sale.slots) inv.setItem(slot, null);
        updateConfirm(holder);
        plugin.msg(p, "&aĐã bán vật phẩm, nhận &e" + plugin.money(sale.total));
    }

    void showHistory(Player p) {
        try (PreparedStatement ps = plugin.db().prepareStatement(
                "SELECT item, quantity, total, created FROM sales WHERE uuid=? ORDER BY id DESC LIMIT 10")) {
            ps.setString(1, p.getUniqueId().toString());
            try (ResultSet rs = ps.executeQuery()) {
                boolean any = false;
                while (rs.next()) {
                    if (!any) plugin.msg(p, "&aLịch sử bán gần đây:");
                    any = true;
                    p.sendMessage(ChatColor.translateAlternateColorCodes('&', "&7- &f" + rs.getInt("quantity") + "x "
                            + rs.getString("item").toLowerCase(Locale.ROOT).replace('_', ' ')
                            + " &7→ &e" + plugin.money(rs.getDouble("total"))
                            + " &8(" + TIME.format(Instant.ofEpochMilli(rs.getLong("created"))) + ")"));
                }
                if (!any) plugin.msg(p, "&7Bạn chưa bán vật phẩm nào.");
            }
        } catch (SQLException ex) {
            plugin.getLogger().severe("Sell database error: " + ex.getMessage());
            plugin.msg(p, "&cLỗi cơ sở dữ liệu. Hãy báo quản trị viên.");
        }
    }

    // ---- /worth ----

    void openWorth(Player p, int requestedPage) {
        List<Map.Entry<Material, Double>> entries = new ArrayList<>(prices.entrySet());
        int pages = Math.max(1, (entries.size() + PAGE - 1) / PAGE);
        int page = Math.max(0, Math.min(requestedPage, pages - 1));
        GuiHolder holder = new GuiHolder("worth", 54, "&8Giá vật phẩm &7(" + (page + 1) + "/" + pages + ")");
        holder.page = page;
        ItemStack filler = plugin.button(Material.GRAY_STAINED_GLASS_PANE, " ");
        for (int i = DEPOSIT_SLOTS; i < 54; i++) holder.getInventory().setItem(i, filler);
        for (int i = 0; i < PAGE && page * PAGE + i < entries.size(); i++) {
            Map.Entry<Material, Double> entry = entries.get(page * PAGE + i);
            ItemStack item = new ItemStack(entry.getKey());
            ItemMeta meta = item.getItemMeta();
            meta.setLore(List.of(ChatColor.translateAlternateColorCodes('&', "&7Giá: &e" + plugin.money(entry.getValue()) + " &7/ cái")));
            item.setItemMeta(meta);
            holder.getInventory().setItem(i, item);
        }
        if (entries.isEmpty()) holder.getInventory().setItem(22, plugin.button(Material.BARRIER, "&cChưa cấu hình giá bán"));
        if (page > 0) holder.getInventory().setItem(45, plugin.button(Material.ARROW, "&eTrang trước"));
        if (page < pages - 1) holder.getInventory().setItem(53, plugin.button(Material.ARROW, "&eTrang sau"));
        p.openInventory(holder.getInventory());
    }

    // ---- listeners ----

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof GuiHolder holder)) return;
        if (!(event.getWhoClicked() instanceof Player p)) return;
        if (holder.type.equals("worth")) {
            event.setCancelled(true);
            if (event.getClickedInventory() != event.getView().getTopInventory()) return;
            int slot = event.getSlot();
            ItemStack clicked = event.getCurrentItem();
            if ((slot == 45 || slot == 53) && clicked != null && clicked.getType() == Material.ARROW) {
                int target = holder.page + (slot == 53 ? 1 : -1);
                Bukkit.getScheduler().runTask(plugin, () -> { if (p.isOnline()) openWorth(p, target); });
            }
        } else if (holder.type.equals("sell")) {
            boolean inTop = event.getClickedInventory() == event.getView().getTopInventory();
            // Buttons are read-only; a double-click would otherwise collect matching items out of the button row.
            if ((inTop && event.getSlot() >= DEPOSIT_SLOTS) || event.getAction() == InventoryAction.COLLECT_TO_CURSOR) {
                event.setCancelled(true);
                if (inTop && event.getSlot() == CONFIRM_SLOT) confirm(p, holder);
                return;
            }
            Bukkit.getScheduler().runTask(plugin, () -> updateConfirm(holder));
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof GuiHolder holder)) return;
        boolean sell = holder.type.equals("sell");
        if (!sell && !holder.type.equals("worth")) return;
        int size = event.getView().getTopInventory().getSize();
        for (int raw : event.getRawSlots()) {
            if (raw < size && (!sell || raw >= DEPOSIT_SLOTS)) { event.setCancelled(true); return; }
        }
        if (sell) Bukkit.getScheduler().runTask(plugin, () -> updateConfirm(holder));
    }

    @EventHandler
    public void onClose(InventoryCloseEvent event) {
        if (!(event.getInventory().getHolder(false) instanceof GuiHolder holder) || !holder.type.equals("sell")) return;
        if (!(event.getPlayer() instanceof Player p)) return;
        for (int i = 0; i < DEPOSIT_SLOTS; i++) {
            ItemStack item = holder.getInventory().getItem(i);
            if (item == null) continue;
            holder.getInventory().setItem(i, null); // clear first so a repeated close event can never return an item twice
            p.getInventory().addItem(item).values()
                    .forEach(left -> p.getWorld().dropItemNaturally(p.getLocation(), left));
        }
    }
}
