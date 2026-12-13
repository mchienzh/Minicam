package vn.myplugin;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;

import java.util.HashMap;
import java.util.Map;

/** Holder for the sell/worth/auction menus. {@code ids} maps a slot to a database id (see AuctionManager). */
final class GuiHolder implements InventoryHolder {
    final String type;
    int page;
    final Map<Integer, Long> ids = new HashMap<>();
    private final Inventory inventory;

    GuiHolder(String type, int size, String title) {
        this.type = type;
        this.inventory = Bukkit.createInventory(this, size, ChatColor.translateAlternateColorCodes('&', title));
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }
}
