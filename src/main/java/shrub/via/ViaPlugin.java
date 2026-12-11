package shrub.via;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Sign;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.HangingSign;
import org.bukkit.block.data.type.WallSign;
import org.bukkit.block.sign.Side;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.EquipmentSlotGroup;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.ShapelessRecipe;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.*;

public final class ViaPlugin extends JavaPlugin implements Listener {
    private static final TextColor ROAD = TextColor.color(0xD9A55B);
    private static final double WALK_MILESTONE = 5000, CHART_MILESTONE = 5000;

    private Settings settings;
    private PathNetwork network;
    private Charting charting;
    private Travel travel;
    private NamespacedKey mapKey, speedKey, recipeKey;
    private final Map<UUID, Location> lastRoadPos = new HashMap<>();
    private long tick;

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onEnable() {
        saveDefaultConfig();
        settings = Settings.from(getConfig());
        mapKey = new NamespacedKey(this, "charting_map");
        speedKey = new NamespacedKey(this, "road_speed");
        recipeKey = new NamespacedKey(this, "charting_map");
        File roads = new File(getDataFolder(), "roads.json");
        network = new PathNetwork(roads);
        try {
            network.load();
        } catch (Exception e) {
            File broken = new File(getDataFolder(), "roads.json.broken-" + System.currentTimeMillis());
            getLogger().severe("Couldn't read roads.json (" + e + "). Starting empty; the old file is kept as " + broken.getName());
            try {
                Files.move(roads.toPath(), broken.toPath());
            } catch (IOException ex) {
                // Carrying on would overwrite the only copy at the next save.
                getLogger().severe("Couldn't set the old file aside either, so the plugin is turning itself off to protect it: " + ex);
                network = null;
                getServer().getPluginManager().disablePlugin(this);
                return;
            }
            network = new PathNetwork(roads);          // drop anything half-read
        }
        charting = new Charting(this);
        travel = new Travel(this);
        getServer().getPluginManager().registerEvents(this, this);
        addRecipe();
        for (Player p : Bukkit.getOnlinePlayers()) p.discoverRecipe(recipeKey);

        Bukkit.getScheduler().runTaskTimer(this, this::tickPlayers, 5L, 5L);
        Bukkit.getScheduler().runTaskTimer(this, this::signParticles, 40L, 40L);
        Bukkit.getScheduler().runTaskTimer(this, this::validateSigns, 1200L, 1200L);
        Bukkit.getScheduler().runTaskTimer(this, this::saveInBackground, 600L, 600L);
        getLogger().info("Via Indignata ready: " + network.nodes().size() + " road markers, " + network.signs().size() + " linked signs.");
    }

    @Override
    public void onDisable() {
        if (charting != null) charting.cancelAll();
        for (Player p : Bukkit.getOnlinePlayers()) setRoadSpeed(p, false);
        save();
    }

    /** Freeze the network here, write the file on another thread. */
    private void saveInBackground() {
        if (!network.isDirty()) return;
        PathNetwork.Snapshot snap = network.snapshot();
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                network.write(snap);
            } catch (Exception e) {
                network.markDirty();               // try again next time
                getLogger().warning("Couldn't save roads.json: " + e);
            }
        });
    }

    /** Save now and wait for it. */
    private void save() {
        if (network == null) return;
        try {
            network.save();
        } catch (Exception e) {
            getLogger().warning("Couldn't save roads.json: " + e);
        }
    }

    public Settings settings() { return settings; }
    public PathNetwork network() { return network; }
    public Charting charting() { return charting; }

    // ------------------------------------------------------------------ messages

    public void say(Player p, Component msg) {
        p.sendMessage(Component.text("✦ ", ROAD).append(msg));
    }

    public void bar(Player p, Component msg) { p.sendActionBar(msg); }

    // ------------------------------------------------------------------ the Charting Map

    public ItemStack chartingMap() {
        ItemStack it = new ItemStack(Material.MAP);
        ItemMeta meta = it.getItemMeta();
        meta.displayName(Component.text("Charting Map", ROAD).decoration(TextDecoration.ITALIC, false));
        meta.lore(List.of(
                Fmt.plain("Right-click a sign: start a road there", NamedTextColor.GRAY),
                Fmt.plain("Right-click the sign at the other end: finish", NamedTextColor.GRAY),
                Fmt.plain("Sneak + right-click: cancel, or edit a sign", NamedTextColor.GRAY)));
        meta.setEnchantmentGlintOverride(true);
        meta.getPersistentDataContainer().set(mapKey, PersistentDataType.BYTE, (byte) 1);
        it.setItemMeta(meta);
        return it;
    }

    public boolean isChartingMap(ItemStack it) {
        if (it == null || it.getType() != Material.MAP || !it.hasItemMeta()) return false;
        return it.getItemMeta().getPersistentDataContainer().has(mapKey, PersistentDataType.BYTE);
    }

    private void addRecipe() {
        Bukkit.removeRecipe(recipeKey);
        ShapelessRecipe r = new ShapelessRecipe(recipeKey, chartingMap());
        r.addIngredient(Material.MAP);
        r.addIngredient(Material.COMPASS);
        Bukkit.addRecipe(r);
    }

    // ------------------------------------------------------------------ events

    @EventHandler
    public void onJoin(PlayerJoinEvent e) { e.getPlayer().discoverRecipe(recipeKey); }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        charting.forget(e.getPlayer());
        setRoadSpeed(e.getPlayer(), false);
        lastRoadPos.remove(e.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent e) {
        if (charting.isCharting(e.getPlayer())) {
            charting.cancel(e.getPlayer());
            say(e.getPlayer(), Component.text("Can't chart a road across dimensions.", NamedTextColor.RED));
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = false)
    public void onInteract(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        Player p = e.getPlayer();
        Block b = e.getClickedBlock();
        boolean holdingMap = isChartingMap(e.getItem());

        // Left-click a linked sign: open the travel map.
        if (e.getAction() == Action.LEFT_CLICK_BLOCK && b != null && Tag.ALL_SIGNS.isTagged(b.getType())) {
            PathNetwork.LinkedSign s = network.sign(b.getWorld().getName(), b.getX(), b.getY(), b.getZ());
            if (s != null && !p.isSneaking()) {
                e.setCancelled(true);
                if (network.node(s.node) == null) { network.removeSign(s.world, s.x, s.y, s.z); return; }
                travel.openTravelMap(p, s.node, s);
            }
            return;
        }
        if (!holdingMap) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        e.setCancelled(true);                     // never turn the Charting Map into a real map

        // Signs: right-click starts a road here, or finishes it if you're already charting.
        // Sneak + right-click edits the sign (Destination / Private / Access point / unlink).
        if (e.getAction() == Action.RIGHT_CLICK_BLOCK && b != null && Tag.ALL_SIGNS.isTagged(b.getType())) {
            if (charting.isCharting(p)) {
                if (p.isSneaking()) charting.cancel(p);
                else charting.finishAtSign(p, b, signName(b));
            } else if (p.isSneaking()) {
                travel.openLinkMenu(p, b, signName(b));
            } else {
                charting.startFromSign(p, b, signName(b));
            }
            return;
        }
        if (charting.isCharting(p)) {
            if (p.isSneaking()) charting.cancel(p);
            else charting.finish(p);
        } else if (p.isSneaking()) {
            travel.openMapMenu(p);
        } else {
            charting.start(p);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        Block b = e.getBlock();
        Player p = e.getPlayer();
        if (!Tag.ALL_SIGNS.isTagged(b.getType())) {
            // Digging out the block a travel sign stands on or hangs from would pop the sign off.
            PathNetwork.LinkedSign held = signHeldBy(b);
            if (held != null && !travel.canEdit(p, held)) {
                e.setCancelled(true);
                bar(p, Component.text("This block holds up " + held.ownerName + "'s travel sign", NamedTextColor.YELLOW));
            }
            return;
        }
        PathNetwork.LinkedSign s = network.sign(b.getWorld().getName(), b.getX(), b.getY(), b.getZ());
        if (s == null) return;
        if (!p.isSneaking()) {
            e.setCancelled(true);
            bar(p, Component.text("This is a travel sign - sneak while breaking to remove it", NamedTextColor.YELLOW));
            return;
        }
        if (!travel.canEdit(p, s)) {
            e.setCancelled(true);
            say(p, Component.text("Only " + s.ownerName + " can remove this travel sign.", NamedTextColor.RED));
            return;
        }
        network.removeSign(s.world, s.x, s.y, s.z);
        say(p, Component.text("Travel sign \"" + s.name + "\" removed.", NamedTextColor.YELLOW));
    }

    @EventHandler(ignoreCancelled = true)
    public void onSignEdit(SignChangeEvent e) {
        Block b = e.getBlock();
        PathNetwork.LinkedSign s = network.sign(b.getWorld().getName(), b.getX(), b.getY(), b.getZ());
        if (s == null) return;
        if (!travel.canEdit(e.getPlayer(), s)) {
            e.setCancelled(true);
            say(e.getPlayer(), Component.text("Only " + s.ownerName + " can rewrite this travel sign.", NamedTextColor.RED));
            return;
        }
        if (e.getSide() != Side.FRONT) return;
        Component first = e.line(0);
        String name = first == null ? "" : PlainTextComponentSerializer.plainText().serialize(first).trim();
        if (!name.isEmpty() && !name.equals(s.name)) {
            s.name = name;
            network.markDirty();
            bar(e.getPlayer(), Component.text("Destination renamed to \"" + name + "\"", NamedTextColor.GOLD));
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent e) { e.blockList().removeIf(this::isLinkedOrHoldsLinked); }

    @EventHandler(ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) { e.blockList().removeIf(this::isLinkedOrHoldsLinked); }

    private boolean isLinkedOrHoldsLinked(Block b) {
        return network.sign(b.getWorld().getName(), b.getX(), b.getY(), b.getZ()) != null || signHeldBy(b) != null;
    }

    private static final BlockFace[] SIGN_SIDES = {BlockFace.UP, BlockFace.DOWN, BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST};

    /** The linked sign that would fall off if this block went away, if any. */
    PathNetwork.LinkedSign signHeldBy(Block b) {
        for (BlockFace face : SIGN_SIDES) {
            Block n = b.getRelative(face);
            PathNetwork.LinkedSign s = network.sign(n.getWorld().getName(), n.getX(), n.getY(), n.getZ());
            if (s == null) continue;
            BlockData d = n.getBlockData();
            boolean held = switch (d) {
                case WallSign wall -> wall.getFacing() == face;                           // on the side of b
                case HangingSign ignored -> face == BlockFace.DOWN;                       // under b
                case org.bukkit.block.data.type.Sign ignored -> face == BlockFace.UP;     // on top of b
                default -> false;                                                         // wall hanging signs hold themselves up
            };
            if (held) return s;
        }
        return null;
    }

    @EventHandler
    public void onMenuClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Menu m)) return;
        e.setCancelled(true);
        if (e.getWhoClicked() instanceof Player p && e.getClickedInventory() == e.getView().getTopInventory()) m.click(p, e.getSlot());
    }

    @EventHandler
    public void onMenuDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Menu) e.setCancelled(true);
    }

    private String signName(Block b) {
        if (!(b.getState() instanceof Sign sign)) return null;
        for (Side side : new Side[]{Side.FRONT, Side.BACK}) {
            for (Component line : sign.getSide(side).lines()) {
                String t = PlainTextComponentSerializer.plainText().serialize(line).trim();
                if (!t.isEmpty()) return t;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ every few ticks

    private void tickPlayers() {
        tick += 5;
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (charting.isCharting(p)) charting.tick(p, tick);
            if (tick % 10 != 0) continue;
            Location l = p.getLocation();
            PathNetwork.Node near = network.nearest(l.getWorld().getName(), l.getX(), l.getY(), l.getZ(), 4.5);
            boolean onRoad = near != null && !p.isFlying() && !p.isGliding() && !p.isSwimming() && p.getVehicle() == null;
            setRoadSpeed(p, onRoad && settings.speedBoost > 0);
            UUID id = p.getUniqueId();
            if (onRoad) {
                Location prev = lastRoadPos.get(id);
                if (prev != null && prev.getWorld() == l.getWorld()) {
                    double d = prev.distance(l);
                    if (d < 20) {                       // ignore teleports
                        PathNetwork.Stats st = network.stats(id);
                        st.walked += d;
                        network.markDirty();
                        milestones(p, st);
                    }
                }
                lastRoadPos.put(id, l);
            } else {
                lastRoadPos.remove(id);
            }
        }
    }

    private void setRoadSpeed(Player p, boolean on) {
        AttributeInstance a = p.getAttribute(Attribute.MOVEMENT_SPEED);
        if (a == null) return;
        boolean has = a.getModifier(speedKey) != null;
        if (on && !has) {
            a.addTransientModifier(new AttributeModifier(speedKey, settings.speedBoost, AttributeModifier.Operation.ADD_SCALAR, EquipmentSlotGroup.ANY));
        } else if (!on && has) {
            a.removeModifier(speedKey);
        }
    }

    private void signParticles() {
        if (!settings.signParticles) return;
        for (PathNetwork.LinkedSign s : network.signs()) {
            World w = Bukkit.getWorld(s.world);
            if (w == null || !w.isChunkLoaded(s.x >> 4, s.z >> 4)) continue;
            Location at = new Location(w, s.x + 0.5, s.y + 0.6, s.z + 0.5);
            for (Player p : w.getPlayers()) {
                if (p.getLocation().distanceSquared(at) < 24 * 24) {
                    p.spawnParticle(Particle.WAX_ON, at, 2, 0.25, 0.25, 0.25, 0);
                }
            }
        }
    }

    /** Signs that were broken by something other than a player (e.g. their wall) get unlinked. */
    private void validateSigns() {
        for (PathNetwork.LinkedSign s : new ArrayList<>(network.signs())) {
            World w = Bukkit.getWorld(s.world);
            if (w == null || !w.isChunkLoaded(s.x >> 4, s.z >> 4)) continue;
            if (!Tag.ALL_SIGNS.isTagged(w.getBlockAt(s.x, s.y, s.z).getType()) || network.node(s.node) == null) {
                network.removeSign(s.world, s.x, s.y, s.z);
            }
        }
    }

    // ------------------------------------------------------------------ stats

    public void milestones(Player p, PathNetwork.Stats st) {
        if (!st.walkedMilestone && st.walked >= WALK_MILESTONE) {
            st.walkedMilestone = true;
            Bukkit.broadcast(Component.text(p.getName() + " has walked 5 km on charted roads: ", NamedTextColor.WHITE)
                    .append(Component.text("[Worn-Out Boots]", NamedTextColor.GREEN)));
        }
        if (!st.chartedMilestone && st.charted >= CHART_MILESTONE) {
            st.chartedMilestone = true;
            Bukkit.broadcast(Component.text(p.getName() + " has charted 5 km of roads: ", NamedTextColor.WHITE)
                    .append(Component.text("[Master of Roads]", NamedTextColor.GREEN)));
        }
    }

    // ------------------------------------------------------------------ /via

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        String sub = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        boolean admin = sender.hasPermission("via.admin");
        switch (sub) {
            case "stats" -> {
                if (!(sender instanceof Player p)) { sender.sendMessage("Players only."); return true; }
                PathNetwork.Stats st = network.stats(p.getUniqueId());
                say(p, Component.text("You've charted " + Fmt.distance(st.charted) + " and walked " + Fmt.distance(st.walked) + " on roads.", NamedTextColor.GOLD));
            }
            case "tutorial" -> {
                if (sender instanceof Player p) p.openBook(travel.tutorial());
            }
            case "info" -> {
                if (!(sender instanceof Player p)) { sender.sendMessage("Players only."); return true; }
                Location l = p.getLocation();
                PathNetwork.Node n = network.nearest(l.getWorld().getName(), l.getX(), l.getY(), l.getZ(), 16);
                if (n == null) { say(p, Component.text("No road within 16 blocks.", NamedTextColor.YELLOW)); return true; }
                Set<Integer> comp = network.component(n.id);
                long signs = network.signs().stream().filter(s -> comp.contains(s.node)).count();
                say(p, Component.text("Nearest marker " + Fmt.distance(Math.sqrt(n.distSq(l.getWorld().getName(), l.getX(), l.getY(), l.getZ())))
                        + " away. This road network has " + comp.size() + " markers and " + signs + " linked signs.", NamedTextColor.GOLD));
                charting.showRoad(p, n.id, 40);
            }
            case "give" -> {
                if (!admin) return noPerm(sender);
                Player target = args.length > 1 ? Bukkit.getPlayerExact(args[1]) : sender instanceof Player p ? p : null;
                if (target == null) { sender.sendMessage("Who? /via give <player>"); return true; }
                target.getInventory().addItem(chartingMap());
                sender.sendMessage("Gave a Charting Map to " + target.getName());
            }
            case "reload" -> {
                if (!admin) return noPerm(sender);
                reloadConfig();
                settings = Settings.from(getConfig());
                sender.sendMessage("Via Indignata settings reloaded.");
            }
            case "save" -> {
                if (!admin) return noPerm(sender);
                try { network.save(); sender.sendMessage("Saved."); } catch (Exception ex) { sender.sendMessage("Save failed: " + ex); }
            }
            case "clearall" -> {
                if (!admin) return noPerm(sender);
                if (args.length < 2 || !args[1].equals("confirm")) {
                    sender.sendMessage("This deletes EVERY road and travel sign. Type: /via clearall confirm");
                    return true;
                }
                charting.cancelAll();
                network.clear();
                save();
                sender.sendMessage("All roads and travel signs deleted.");
            }
            case "selftest" -> {
                if (!admin) return noPerm(sender);
                if (!settings.allowSelftest) { sender.sendMessage("Self-test is off (admin.allow-selftest in config). It builds and deletes blocks - only use it on a test world."); return true; }
                new SelfTest(this).run(sender);
            }
            default -> {
                sender.sendMessage(Component.text("Via Indignata", ROAD).append(Component.text(" - fast travel along roads you build", NamedTextColor.GRAY)));
                sender.sendMessage(Component.text(" Craft a Charting Map from an empty map + compass.", NamedTextColor.GRAY));
                sender.sendMessage(Component.text(" /via tutorial  /via stats  /via info", NamedTextColor.GRAY));
                if (settings.guideUrl != null && !settings.guideUrl.isBlank())
                    sender.sendMessage(Component.text(" ").append(Travel.guideLink(settings.guideUrl).color(NamedTextColor.GOLD)));
                if (admin) sender.sendMessage(Component.text(" admin: /via give [player]  /via reload  /via save  /via clearall", NamedTextColor.DARK_GRAY));
            }
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        if (args.length != 1) return List.of();
        List<String> opts = new ArrayList<>(List.of("tutorial", "stats", "info"));
        if (sender.hasPermission("via.admin")) opts.addAll(List.of("give", "reload", "save", "clearall"));
        opts.removeIf(o -> !o.startsWith(args[0].toLowerCase(Locale.ROOT)));
        return opts;
    }

    private boolean noPerm(CommandSender s) {
        s.sendMessage(Component.text("That's for admins.", NamedTextColor.RED));
        return true;
    }

    // used by SelfTest
    Travel travel() { return travel; }
}
