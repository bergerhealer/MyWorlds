package com.bergerkiller.bukkit.mw.portal;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Level;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.projectiles.ProjectileSource;

import com.bergerkiller.bukkit.common.Task;
import com.bergerkiller.bukkit.common.component.LibraryComponent;
import com.bergerkiller.bukkit.common.math.Matrix4x4;
import com.bergerkiller.bukkit.common.utils.CommonUtil;
import com.bergerkiller.bukkit.common.utils.EntityUtil;
import com.bergerkiller.bukkit.mw.MyWorlds;
import com.bergerkiller.bukkit.mw.PortalType;

/**
 * Keeps portal-triggering pearls alive as teleport requests even if they hit
 * something and are removed while a destination is being searched.
 */
public class PortalPearlTracker implements Listener, LibraryComponent {
    private static final int TIMEOUT_TICKS = 1200;
    private static final int DEAD_PEARL_TIMEOUT_TICKS = 200;

    private final MyWorlds plugin;
    private final Consumer<Entry> portalCallback;
    private final ActivePearlMap activePearls = new ActivePearlMap();
    private Task task;

    public PortalPearlTracker(MyWorlds plugin, Consumer<Entry> portalCallback) {
        this.plugin = plugin;
        this.portalCallback = portalCallback;
    }

    @Override
    public void enable() {
        plugin.register(this);
        task = new Task(plugin) {
            @Override
            public void run() {
                tick();
            }
        }.start(1, 1);
    }

    @Override
    public void disable() {
        Task.stop(task);
        task = null;
        for (Entry entry : activePearls.snapshot()) {
            activePearls.finish(entry);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerTeleport(PlayerTeleportEvent event) {
        if (event.getCause() == TeleportCause.ENDER_PEARL) {
            Entry entry = activePearls.getByPlayer(event.getPlayer().getUniqueId());
            if (entry != null && entry.isActive()) {
                event.setCancelled(true);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        Entry entry = activePearls.getByPlayer(event.getPlayer().getUniqueId());
        if (entry != null) {
            activePearls.finish(entry);
        }
    }

    /**
     * Captures the trigger synchronously, before the pearl can hit a block.
     * Returns true if this event is handled by the tracker.
     */
    public boolean track(Block portalBlock, EnderPearl pearl) {
        Entry existing = activePearls.getByPearl(pearl.getUniqueId());
        if (existing != null) {
            if (existing.isActive()) {
                existing.refresh(CommonUtil.getServerTicks());
            }
            return true;
        }
        ProjectileSource shooter = pearl.getShooter();
        if (!(shooter instanceof Player)) {
            return false;
        }
        Player player = (Player) shooter;
        if (!canTeleportPlayer(player)) {
            return false;
        }

        PortalType portalType = PortalType.findPortalType(portalBlock);
        if (portalType == null ||
                (portalType == PortalType.NETHER && !MyWorlds.enderPearlsActivateNetherPortals) ||
                plugin.isPortalFiltered(portalType, portalBlock) ||
                (portalType == PortalType.NETHER && EntityUtil.getPortalCooldown(pearl) > 0)
        ) {
            return false;
        }
        PortalDestination.FindResults results = PortalDestination.findFromPortal(portalType, portalBlock);
        if (!results.isAvailable() || results.getDestination().getMode() == PortalMode.VANILLA) {
            return false;
        }

        activePearls.start(new Entry(pearl, player, portalBlock, portalType, EntityUtil.getPortalCooldown(pearl)));
        return true;
    }

    void tick() {
        if (activePearls.isEmpty()) {
            return;
        }

        int currentTick = CommonUtil.getServerTicks();
        for (Entry entry : activePearls.snapshot()) {
            // Clean up dead pearls over time
            if (entry.isActive() && entry.pearl.isDead() &&
                    currentTick - entry.lastPortalTick >= DEAD_PEARL_TIMEOUT_TICKS
            ) {
                activePearls.finish(entry);
                continue;
            }

            // Handle active pearls
            if (!entry.canTeleport()) {
                activePearls.finish(entry);
            } else if (++entry.ticks > TIMEOUT_TICKS) {
                plugin.getLogger().log(Level.WARNING, "Timed out waiting for portal teleport of " +
                        entry.player.getName() + " triggered by an ender pearl");
                activePearls.finish(entry);
            } else if (!entry.waiting) {
                entry.retry = false;
                portalCallback.accept(entry);
                if (!entry.retry && !entry.waiting && entry.isActive()) {
                    activePearls.finish(entry);
                }
            }
            if (!entry.isActive()) {
                activePearls.finish(entry);
            }
        }
    }

    private static boolean canTeleportPlayer(Player player) {
        return player.isOnline() && player.isValid() && !player.isDead();
    }

    private static final class ActivePearlMap {
        private final Map<UUID, Entry> byPlayer = new HashMap<>();
        private final Map<UUID, Entry> byPearl = new HashMap<>();

        void start(Entry entry) {
            Entry previous = getByPlayer(entry.player.getUniqueId());
            if (previous != null) {
                finish(previous);
            }
            previous = getByPearl(entry.pearl.getUniqueId());
            if (previous != null) {
                finish(previous);
            }
            byPlayer.put(entry.player.getUniqueId(), entry);
            byPearl.put(entry.pearl.getUniqueId(), entry);
        }

        void finish(Entry entry) {
            entry.finish(false);
            byPlayer.remove(entry.player.getUniqueId(), entry);
            byPearl.remove(entry.pearl.getUniqueId(), entry);
        }

        Entry getByPlayer(UUID playerId) {
            return byPlayer.get(playerId);
        }

        Entry getByPearl(UUID pearlId) {
            return byPearl.get(pearlId);
        }

        boolean isEmpty() {
            return byPlayer.isEmpty();
        }

        Collection<Entry> snapshot() {
            return new ArrayList<>(byPlayer.values());
        }
    }

    public static final class Entry {
        private final EnderPearl pearl;
        private final Player player;
        private final World playerFromWorld;
        private final Block portalBlock;
        private final PortalType portalType;
        private final Location entryLocation;
        private final int portalCooldown;
        private int lastPortalTick;
        private int ticks;
        private boolean retry;
        private boolean waiting;
        private boolean active = true;

        Entry(EnderPearl pearl, Player player, Block portalBlock, PortalType portalType, int portalCooldown) {
            this(pearl, player, portalBlock, portalType, portalCooldown, CommonUtil.getServerTicks());
        }

        Entry(EnderPearl pearl, Player player, Block portalBlock, PortalType portalType, int portalCooldown,
              int createdTick) {
            this.pearl = pearl;
            this.player = player;
            this.playerFromWorld = player.getWorld();
            this.portalBlock = portalBlock;
            this.portalType = portalType;
            this.entryLocation = pearl.getLocation().clone();
            this.portalCooldown = portalCooldown;
            this.lastPortalTick = createdTick;
        }

        private void refresh(int currentTick) {
            lastPortalTick = currentTick;
            ticks = 0;
        }

        public Player getPlayer() {
            return player;
        }

        public Block getPortalBlock() {
            return portalBlock;
        }

        public PortalType getPortalType() {
            return portalType;
        }

        public Location getEntryLocation() {
            return entryLocation;
        }

        /**
         * Gets the source coordinate frame for transforming this pearl's entry
         * position and its player's orientation and velocity to the destination.
         * Nether portals use their frame's orientation; other portal types use
         * the captured pearl position and the player's current view direction.
         *
         * @return source portal transformation
         */
        public Matrix4x4 getSourcePortalTransform() {
            if (portalType == PortalType.NETHER) {
                return portalType.getTransform(portalBlock, player);
            }
            Location location = getEntryLocation().clone();
            Location eyeLocation = player.getEyeLocation();
            location.setYaw(eyeLocation.getYaw());
            location.setPitch(eyeLocation.getPitch());
            return Matrix4x4.fromLocation(location);
        }

        public int getPortalCooldown() {
            return portalCooldown;
        }

        public boolean isActive() {
            return active;
        }

        public boolean canTeleport() {
            return active && canTeleportPlayer(player) &&
                    player.getWorld() == playerFromWorld;
        }

        public void retry() {
            retry = true;
        }

        public void waitForTeleport() {
            waiting = true;
        }

        public void finish(boolean success) {
            if (active) {
                active = false;
                if (success && pearl.isValid()) {
                    pearl.remove();
                }
            }
        }
    }
}
