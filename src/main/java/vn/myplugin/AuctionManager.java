package vn.myplugin;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.*;

/**
 * /ah auction house. Every state change (list, buy, cancel, claim) is one SQLite transaction on the shared
 * connection, and items are only handed out after the row that owned them is gone, so an item can be lost on
 * a crash but never duplicated. In the "yours" menu, listing ids are stored positive and return ids negative.
 */
final class AuctionManager implements Listener {
    private static final int PAGE = 45;

    private final MyPlugin plugin;
    private final Map<UUID, Pending> pendingBuy = new HashMap<>();

    private record Pending(long id, long until) {}
    private record Listing(long id, UUID seller, String sellerName, double price, ItemStack item) {}
    private interface Action { void run() throws SQLException; }

    AuctionManager(MyPlugin plugin) throws SQLException {
        this.plugin = plugin;
        try (Statement st = plugin.db().createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS auction_listings (id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "seller TEXT NOT NULL, seller_name TEXT NOT NULL, item BLOB NOT NULL, price REAL NOT NULL, "
                    + "created INTEGER NOT NULL, expires INTEGER NOT NULL)");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS auction_returns (id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "owner TEXT NOT NULL, item BLOB NOT NULL, reason TEXT NOT NULL, created INTEGER NOT NULL)");
        }
    }

    // ---- commands ----

    void command(Player p, String[] args) {
        try {
            if (args.length == 0) openBrowse(p, 0);
            else if (args.length == 2 && args[0].equalsIgnoreCase("sell")) list(p, args[1]);
            else if (args.length == 1 && args[0].equalsIgnoreCase("items")) openYours(p);
            else plugin.msg(p, "&cDùng: /ah | /ah sell <giá> | /ah items");
        } catch (SQLException ex) {
            fail(p, ex);
        }
    }

    private void list(Player p, String rawPrice) throws SQLException {
        ItemStack hand = p.getInventory().getItemInMainHand();
        if (hand.getType().isAir()) { plugin.msg(p, "&cBạn phải cầm vật phẩm trên tay."); return; }
        if (plugin.isMenuCompass(hand)) { plugin.msg(p, "&cKhông thể đăng bán vật phẩm này."); return; }
        double min = plugin.getConfig().getDouble("settings.auction.min-price", 1.0);
        double max = plugin.getConfig().getDouble("settings.auction.max-price", 1_000_000_000.0);
        double parsed;
        try { parsed = Double.parseDouble(rawPrice); } catch (NumberFormatException ex) { parsed = Double.NaN; }
        if (!Double.isFinite(parsed) || parsed < min || parsed > max) {
            plugin.msg(p, "&cGiá không hợp lệ. Giá phải từ &e" + plugin.money(min) + " &cđến &e" + plugin.money(max));
            return;
        }
        double price = Math.round(parsed * 100.0) / 100.0;
        sweepExpired();
        int limit = limitFor(p);
        long now = System.currentTimeMillis();
        long expires = now + plugin.getConfig().getLong("settings.auction.duration-days", 7) * 86_400_000L;
        ItemStack snapshot = hand.clone();
        byte[] bytes = snapshot.serializeAsBytes();
        boolean ok = plugin.transaction(() -> {
            try (PreparedStatement ps = plugin.db().prepareStatement("SELECT COUNT(*) FROM auction_listings WHERE seller=?")) {
                ps.setString(1, p.getUniqueId().toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getInt(1) >= limit) return false;
                }
            }
            try (PreparedStatement ps = plugin.db().prepareStatement(
                    "INSERT INTO auction_listings(seller,seller_name,item,price,created,expires) VALUES(?,?,?,?,?,?)")) {
                ps.setString(1, p.getUniqueId().toString());
                ps.setString(2, p.getName());
                ps.setBytes(3, bytes);
                ps.setDouble(4, price);
                ps.setLong(5, now);
                ps.setLong(6, expires);
                ps.executeUpdate();
            }
            return true;
        });
        if (!ok) { plugin.msg(p, "&cBạn đã đạt giới hạn &f" + limit + " &cvật phẩm đang đăng bán."); return; }
        p.getInventory().setItemInMainHand(null); // only after the listing is committed
        plugin.msg(p, "&aĐã đăng bán &f" + name(snapshot) + " x" + snapshot.getAmount() + " &avới giá &e" + plugin.money(price));
    }

    private int limitFor(Player p) {
        String base = "settings.auction.limits.";
        if (p.hasPermission("myplugin.ah.premium")) return plugin.getConfig().getInt(base + "premium", 25);
        if (p.hasPermission("myplugin.ah.expanded")) return plugin.getConfig().getInt(base + "expanded", 10);
        return plugin.getConfig().getInt(base + "default", 5);
    }

    /** Moves expired listings to their owners' return box. Called before every read/write of listings. */
    private void sweepExpired() throws SQLException {
        long now = System.currentTimeMillis();
        plugin.transaction(() -> {
            try (PreparedStatement move = plugin.db().prepareStatement("INSERT INTO auction_returns(owner,item,reason,created) "
                    + "SELECT seller,item,'expired',? FROM auction_listings WHERE expires<=?");
                 PreparedStatement delete = plugin.db().prepareStatement("DELETE FROM auction_listings WHERE expires<=?")) {
                move.setLong(1, now);
                move.setLong(2, now);
                move.executeUpdate();
                delete.setLong(1, now);
                delete.executeUpdate();
            }
            return true;
        });
    }

    // ---- menus ----

    private void openBrowse(Player p, int requestedPage) throws SQLException {
        sweepExpired();
        GuiHolder holder = new GuiHolder("ah", 54, "&8Sàn đấu giá");
        holder.page = Math.max(0, requestedPage);
        fillBar(holder);
        boolean more = false;
        try (PreparedStatement ps = plugin.db().prepareStatement(
                "SELECT id, seller_name, item, price, expires FROM auction_listings ORDER BY id DESC LIMIT ? OFFSET ?")) {
            ps.setInt(1, PAGE + 1);
            ps.setInt(2, holder.page * PAGE);
            try (ResultSet rs = ps.executeQuery()) {
                int slot = 0;
                while (rs.next()) {
                    if (slot >= PAGE) { more = true; break; }
                    ItemStack shown = decode(rs.getBytes("item"));
                    if (shown == null) continue;
                    addLore(shown, "", "&7Giá: &e" + plugin.money(rs.getDouble("price")),
                            "&7Người bán: &f" + rs.getString("seller_name"),
                            "&7Còn lại: &f" + remaining(rs.getLong("expires")), "&aNhấn để mua");
                    holder.ids.put(slot, rs.getLong("id"));
                    holder.getInventory().setItem(slot++, shown);
                }
            }
        }
        if (holder.page > 0) holder.getInventory().setItem(45, plugin.button(Material.ARROW, "&eTrang trước"));
        if (more) holder.getInventory().setItem(53, plugin.button(Material.ARROW, "&eTrang sau"));
        holder.getInventory().setItem(47, plugin.button(Material.CHEST, "&6Vật phẩm của bạn", "&7Xem, hủy và nhận lại vật phẩm"));
        holder.getInventory().setItem(49, plugin.button(Material.SUNFLOWER, "&eSố dư: " + plugin.money(plugin.balance(p.getUniqueId(), p.getName()))));
        p.openInventory(holder.getInventory());
    }

    private void openYours(Player p) throws SQLException {
        sweepExpired();
        GuiHolder holder = new GuiHolder("yours", 54, "&8Vật phẩm của bạn");
        fillBar(holder);
        int slot = 0;
        try (PreparedStatement ps = plugin.db().prepareStatement(
                "SELECT id, item, price, expires FROM auction_listings WHERE seller=? ORDER BY id")) {
            ps.setString(1, p.getUniqueId().toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next() && slot < PAGE) {
                    ItemStack shown = decode(rs.getBytes("item"));
                    if (shown == null) continue;
                    addLore(shown, "", "&7Đang bán với giá: &e" + plugin.money(rs.getDouble("price")),
                            "&7Còn lại: &f" + remaining(rs.getLong("expires")), "&cNhấn để hủy đăng bán");
                    holder.ids.put(slot, rs.getLong("id"));
                    holder.getInventory().setItem(slot++, shown);
                }
            }
        }
        try (PreparedStatement ps = plugin.db().prepareStatement("SELECT id, item, reason FROM auction_returns WHERE owner=? ORDER BY id")) {
            ps.setString(1, p.getUniqueId().toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next() && slot < PAGE) {
                    ItemStack shown = decode(rs.getBytes("item"));
                    if (shown == null) continue;
                    addLore(shown, "", "&7Lý do: &f" + (rs.getString("reason").equals("expired") ? "hết hạn" : "đã hủy"), "&aNhấn để nhận lại");
                    holder.ids.put(slot, -rs.getLong("id"));
                    holder.getInventory().setItem(slot++, shown);
                }
            }
        }
        if (slot == 0) holder.getInventory().setItem(22, plugin.button(Material.BARRIER, "&7Bạn không có vật phẩm nào"));
        holder.getInventory().setItem(49, plugin.button(Material.ARROW, "&eQuay lại sàn"));
        p.openInventory(holder.getInventory());
    }

    private void fillBar(GuiHolder holder) {
        ItemStack filler = plugin.button(Material.GRAY_STAINED_GLASS_PANE, " ");
        for (int i = PAGE; i < 54; i++) holder.getInventory().setItem(i, filler);
    }

    // ---- actions ----

    private void buy(Player p, long id, int page) throws SQLException {
        sweepExpired();
        long now = System.currentTimeMillis();
        Pending pending = pendingBuy.get(p.getUniqueId());
        if (pending == null || pending.id != id || pending.until < now) {
            pendingBuy.put(p.getUniqueId(), new Pending(id, now + 10_000));
            plugin.msg(p, "&eNhấn lần nữa trong 10 giây để xác nhận mua.");
            return;
        }
        pendingBuy.remove(p.getUniqueId());
        Listing[] bought = new Listing[1];
        String[] failure = new String[1];
        boolean ok = plugin.transaction(() -> {
            Listing l = findListing(id, now);
            if (l == null) { failure[0] = "&cVật phẩm này không còn trên sàn."; return false; }
            if (l.item == null) { failure[0] = "&cVật phẩm này bị lỗi dữ liệu, hãy báo quản trị viên."; return false; }
            if (l.seller.equals(p.getUniqueId())) { failure[0] = "&cBạn không thể mua vật phẩm của chính mình."; return false; }
            if (!fits(p, l.item)) { failure[0] = "&cTúi đồ không đủ chỗ, chưa trừ tiền."; return false; }
            double buyerBalance = plugin.balance(p.getUniqueId(), p.getName());
            if (buyerBalance < l.price) { failure[0] = "&cBạn không đủ tiền."; return false; }
            double sellerNext = plugin.balance(l.seller, l.sellerName) + l.price;
            if (!Double.isFinite(sellerNext)) { failure[0] = "&cGiao dịch không hợp lệ."; return false; }
            plugin.setBalance(p.getUniqueId(), p.getName(), buyerBalance - l.price);
            plugin.setBalance(l.seller, l.sellerName, sellerNext);
            try (PreparedStatement ps = plugin.db().prepareStatement("DELETE FROM auction_listings WHERE id=?")) {
                ps.setLong(1, l.id);
                if (ps.executeUpdate() != 1) { failure[0] = "&cVật phẩm này không còn trên sàn."; return false; }
            }
            bought[0] = l;
            return true;
        });
        if (!ok) { plugin.msg(p, failure[0] != null ? failure[0] : "&cGiao dịch thất bại."); return; }
        Listing l = bought[0];
        give(p, l.item);
        plugin.msg(p, "&aĐã mua &f" + name(l.item) + " x" + l.item.getAmount() + " &atừ &f" + l.sellerName + " &avới giá &e" + plugin.money(l.price));
        Player seller = Bukkit.getPlayer(l.seller);
        if (seller != null) plugin.msg(seller, "&f" + p.getName() + " &ađã mua &f" + name(l.item) + " x" + l.item.getAmount() + " &avới giá &e" + plugin.money(l.price));
        later(p, () -> openBrowse(p, page));
    }

    private void cancel(Player p, long listingId) throws SQLException {
        long now = System.currentTimeMillis();
        boolean ok = plugin.transaction(() -> {
            byte[] bytes;
            try (PreparedStatement ps = plugin.db().prepareStatement("SELECT item FROM auction_listings WHERE id=? AND seller=?")) {
                ps.setLong(1, listingId);
                ps.setString(2, p.getUniqueId().toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return false;
                    bytes = rs.getBytes(1);
                }
            }
            try (PreparedStatement ps = plugin.db().prepareStatement("DELETE FROM auction_listings WHERE id=?")) {
                ps.setLong(1, listingId);
                if (ps.executeUpdate() != 1) return false;
            }
            try (PreparedStatement ps = plugin.db().prepareStatement(
                    "INSERT INTO auction_returns(owner,item,reason,created) VALUES(?,?,'cancelled',?)")) {
                ps.setString(1, p.getUniqueId().toString());
                ps.setBytes(2, bytes);
                ps.setLong(3, now);
                ps.executeUpdate();
            }
            return true;
        });
        plugin.msg(p, ok ? "&aĐã hủy đăng bán. Vật phẩm đang chờ bạn nhận lại." : "&cKhông tìm thấy vật phẩm này.");
    }

    private void claim(Player p, long returnId) throws SQLException {
        ItemStack[] item = new ItemStack[1];
        String[] failure = new String[1];
        boolean ok = plugin.transaction(() -> {
            byte[] bytes;
            try (PreparedStatement ps = plugin.db().prepareStatement("SELECT item FROM auction_returns WHERE id=? AND owner=?")) {
                ps.setLong(1, returnId);
                ps.setString(2, p.getUniqueId().toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) { failure[0] = "&cKhông tìm thấy vật phẩm này."; return false; }
                    bytes = rs.getBytes(1);
                }
            }
            ItemStack decoded = decode(bytes);
            if (decoded == null) { failure[0] = "&cVật phẩm này bị lỗi dữ liệu, hãy báo quản trị viên."; return false; }
            if (!fits(p, decoded)) { failure[0] = "&cTúi đồ không đủ chỗ."; return false; }
            try (PreparedStatement ps = plugin.db().prepareStatement("DELETE FROM auction_returns WHERE id=?")) {
                ps.setLong(1, returnId);
                if (ps.executeUpdate() != 1) { failure[0] = "&cKhông tìm thấy vật phẩm này."; return false; }
            }
            item[0] = decoded;
            return true;
        });
        if (!ok) { plugin.msg(p, failure[0] != null ? failure[0] : "&cKhông thể nhận vật phẩm."); return; }
        give(p, item[0]);
        plugin.msg(p, "&aĐã nhận lại &f" + name(item[0]) + " x" + item[0].getAmount());
    }

    private Listing findListing(long id, long now) throws SQLException {
        try (PreparedStatement ps = plugin.db().prepareStatement(
                "SELECT seller, seller_name, item, price FROM auction_listings WHERE id=? AND expires>?")) {
            ps.setLong(1, id);
            ps.setLong(2, now);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new Listing(id, UUID.fromString(rs.getString("seller")), rs.getString("seller_name"),
                        rs.getDouble("price"), decode(rs.getBytes("item")));
            }
        }
    }

    // ---- listeners ----

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof GuiHolder holder) || !isAuction(holder)) return;
        event.setCancelled(true);
        if (event.getClickedInventory() != event.getView().getTopInventory()) return;
        if (!(event.getWhoClicked() instanceof Player p)) return;
        int slot = event.getSlot();
        ItemStack clicked = event.getCurrentItem();
        boolean arrow = clicked != null && clicked.getType() == Material.ARROW;
        try {
            if (holder.type.equals("ah")) {
                if (slot == 45 && arrow) later(p, () -> openBrowse(p, holder.page - 1));
                else if (slot == 53 && arrow) later(p, () -> openBrowse(p, holder.page + 1));
                else if (slot == 47) later(p, () -> openYours(p));
                else if (holder.ids.containsKey(slot)) buy(p, holder.ids.get(slot), holder.page);
            } else {
                if (slot == 49 && arrow) { later(p, () -> openBrowse(p, 0)); return; }
                Long id = holder.ids.get(slot);
                if (id == null) return;
                if (id > 0) cancel(p, id); else claim(p, -id);
                later(p, () -> openYours(p));
            }
        } catch (SQLException ex) {
            fail(p, ex);
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof GuiHolder holder) || !isAuction(holder)) return;
        int size = event.getView().getTopInventory().getSize();
        for (int raw : event.getRawSlots()) {
            if (raw < size) { event.setCancelled(true); return; }
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        pendingBuy.remove(event.getPlayer().getUniqueId());
    }

    // ---- helpers ----

    private boolean isAuction(GuiHolder holder) {
        return holder.type.equals("ah") || holder.type.equals("yours");
    }

    private void later(Player p, Action action) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!p.isOnline()) return;
            try { action.run(); } catch (SQLException ex) { fail(p, ex); }
        });
    }

    private void fail(Player p, SQLException ex) {
        plugin.getLogger().severe("Auction database error: " + ex.getMessage());
        plugin.msg(p, "&cLỗi cơ sở dữ liệu. Hãy báo quản trị viên.");
    }

    private ItemStack decode(byte[] bytes) {
        try { return ItemStack.deserializeBytes(bytes); }
        catch (RuntimeException ex) {
            plugin.getLogger().warning("Skipping unreadable auction item: " + ex.getMessage());
            return null;
        }
    }

    private boolean fits(Player p, ItemStack item) {
        int remaining = item.getAmount();
        for (ItemStack stack : p.getInventory().getStorageContents()) {
            if (stack == null || stack.getType().isAir()) remaining -= item.getMaxStackSize();
            else if (stack.isSimilar(item)) remaining -= stack.getMaxStackSize() - stack.getAmount();
            if (remaining <= 0) return true;
        }
        return false;
    }

    private void give(Player p, ItemStack item) {
        p.getInventory().addItem(item).values().forEach(left -> p.getWorld().dropItemNaturally(p.getLocation(), left));
    }

    private void addLore(ItemStack item, String... lines) {
        ItemMeta meta = item.getItemMeta();
        List<String> lore = meta.hasLore() ? new ArrayList<>(meta.getLore()) : new ArrayList<>();
        for (String line : lines) lore.add(ChatColor.translateAlternateColorCodes('&', line));
        meta.setLore(lore);
        item.setItemMeta(meta);
    }

    private String name(ItemStack item) {
        ItemMeta meta = item.getItemMeta();
        if (meta != null && meta.hasDisplayName()) return meta.getDisplayName();
        return item.getType().name().toLowerCase(Locale.ROOT).replace('_', ' ');
    }

    private String remaining(long expires) {
        long ms = Math.max(0, expires - System.currentTimeMillis());
        long hours = ms / 3_600_000L;
        return hours >= 24 ? (hours / 24) + " ngày " + (hours % 24) + " giờ" : hours + " giờ " + (ms / 60_000L % 60) + " phút";
    }
}
