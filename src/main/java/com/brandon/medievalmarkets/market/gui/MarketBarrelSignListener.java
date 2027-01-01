package com.brandon.medievalmarkets.market.gui;

import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Sign;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Locale;

public final class MarketBarrelSignListener implements Listener {

    private static final BlockFace[] ADJACENT_FACES = {
            BlockFace.NORTH,
            BlockFace.SOUTH,
            BlockFace.EAST,
            BlockFace.WEST,
            BlockFace.UP,
            BlockFace.DOWN
    };

    private final MarketGUI gui;

    public MarketBarrelSignListener(JavaPlugin plugin, MarketGUI gui) {
        this.gui = gui;
    }

    /**
     * BaB plot/anti-grief may cancel the interact event before we see it.
     * Run even if cancelled so a legitimate market barrel remains usable.
     *
     * Canonical market interface:
     * any [market] sign directly adjacent to a barrel makes that barrel a market.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onInteract(PlayerInteractEvent e) {

        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK) return;

        Block clicked = e.getClickedBlock();
        if (clicked == null) return;

        Player player = e.getPlayer();

        // CASE 1: Player clicked a BARREL.
        if (clicked.getType() == Material.BARREL) {
            if (!hasAdjacentMarketSign(clicked)) return;

            e.setCancelled(true);
            gui.openMain(player, 0);
            return;
        }

        // CASE 2: Player clicked a SIGN.
        if (!isSign(clicked.getType())) return;

        Sign sign;
        try {
            sign = (Sign) clicked.getState();
        } catch (ClassCastException ex) {
            return;
        }

        if (!isMarketSign(sign)) return;
        if (!hasAdjacentBarrel(clicked)) return;

        e.setCancelled(true);
        gui.openMain(player, 0);
    }

    private boolean isSign(Material material) {
        return material != null && material.name().endsWith("_SIGN");
    }

    private boolean isMarketSign(Sign sign) {
        for (String line : sign.getLines()) {
            if (line == null) continue;
            if (line.toLowerCase(Locale.ROOT).contains("[market]")) return true;
        }
        return false;
    }

    private boolean hasAdjacentMarketSign(Block barrel) {
        for (BlockFace face : ADJACENT_FACES) {
            Block relative = barrel.getRelative(face);
            if (!isSign(relative.getType())) continue;

            try {
                Sign sign = (Sign) relative.getState();
                if (isMarketSign(sign)) return true;
            } catch (ClassCastException ignored) {
                // Not a Bukkit Sign state after all; continue scanning.
            }
        }
        return false;
    }

    private boolean hasAdjacentBarrel(Block signBlock) {
        for (BlockFace face : ADJACENT_FACES) {
            if (signBlock.getRelative(face).getType() == Material.BARREL) {
                return true;
            }
        }
        return false;
    }
}