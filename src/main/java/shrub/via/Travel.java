package shrub.via;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.AbstractHorse;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.BoundingBox;

import java.util.*;

/** The travel map, warping between signs, sign linking and the Charting Map menu. */
public final class Travel {
    private static final TextColor ROAD = TextColor.color(0xD9A55B);

    private final ViaPlugin plugin;
    private final Map<UUID, Long> fatigueUntil = new HashMap<>();
    private final Set<UUID> warping = new HashSet<>();

    public Travel(ViaPlugin plugin) { this.plugin = plugin; }

    // ------------------------------------------------------------------ travel map

    /** Destinations this viewer may travel to from a node, nearest along the road first. */
    List<PathNetwork.LinkedSign> destinations(UUID viewer, int fromNode, PathNetwork.LinkedSign fromSign, Map<Integer, Double> dist) {
        List<PathNetwork.LinkedSign> dests = new ArrayList<>();
        for (PathNetwork.LinkedSign s : plugin.network().signs()) {
            if (!dist.containsKey(s.node)) continue;
            if (fromSign != null && s.key().equals(fromSign.key())) continue;
            if (s.type == PathNetwork.SignType.ACCESS) continue;
            if (s.type == PathNetwork.SignType.PRIVATE && !viewer.toString().equals(s.owner)) continue;
            dests.add(s);
        }
        dests.sort(Comparator.comparingDouble(s -> dist.get(s.node)));
        return dests;
    }

    public void openTravelMap(Player p, int fromNode, PathNetwork.LinkedSign fromSign) {
        PathNetwork net = plugin.network();
        Map<Integer, Double> dist = net.roadDistances(fromNode);
        List<PathNetwork.LinkedSign> dests = destinations(p.getUniqueId(), fromNode, fromSign, dist);
        if (dests.isEmpty()) {
            plugin.say(p, Component.text("No other destinations on this road yet. Link a sign somewhere else along it!", NamedTextColor.YELLOW));
            return;
        }
        if (plugin.settings().directWarp && dests.size() == 1) {
            warp(p, dests.get(0));
            return;
        }
        int rows = Math.min(6, (dests.size() + 8) / 9);
        String title = fromSign != null ? "Travel from " + fromSign.name : "Travel Map";
        Menu m = new Menu(rows, Component.text(title.length() > 32 ? title.substring(0, 32) : title, ROAD));
        int slot = 0;
        for (PathNetwork.LinkedSign s : dests) {
            if (slot >= rows * 9) break;
            Material icon = Material.matchMaterial(s.icon == null ? "OAK_SIGN" : s.icon);
            if (icon == null || !icon.isItem() || icon.isAir()) icon = Material.OAK_SIGN;
            List<String> lore = new ArrayList<>();
            lore.add(Fmt.distance(dist.get(s.node)) + " along the road");
            lore.add(s.x + ", " + s.y + ", " + s.z);
            if (s.type == PathNetwork.SignType.PRIVATE) lore.add("Private - only you can see this");
            else if (s.ownerName != null) lore.add("Set up by " + s.ownerName);
            lore.add("");
            lore.add("Click to travel");
            ItemStack it = Fmt.item(icon, Component.text(s.name, s.type == PathNetwork.SignType.PRIVATE ? NamedTextColor.LIGHT_PURPLE : NamedTextColor.GOLD),
                    lore.toArray(new String[0]));
            final PathNetwork.LinkedSign target = s;
            m.set(slot++, it, pl -> { pl.closeInventory(); warp(pl, target); });
        }
        m.open(p);
        p.playSound(p.getLocation(), Sound.ITEM_BOOK_PAGE_TURN, 0.8f, 1.1f);
    }

    // ------------------------------------------------------------------ warping

    public void warp(Player p, PathNetwork.LinkedSign dest) {
        UUID id = p.getUniqueId();
        if (warping.contains(id)) { plugin.say(p, Component.text("You're already travelling.", NamedTextColor.RED)); return; }
        if (plugin.charting().isCharting(p)) { plugin.say(p, Component.text("Can't travel while charting.", NamedTextColor.RED)); return; }
        long now = System.currentTimeMillis();
        long until = fatigueUntil.getOrDefault(id, 0L);
        if (until > now) {
            plugin.say(p, Component.text("Too tired to travel again for " + ((until - now) / 1000 + 1) + "s (travel fatigue).", NamedTextColor.RED));
            return;
        }
        Entity vehicle = p.getVehicle();
        if (vehicle != null && !(vehicle instanceof AbstractHorse)) {
            plugin.say(p, Component.text("Get out of your " + vehicle.getType().name().toLowerCase(Locale.ROOT).replace('_', ' ') + " to travel.", NamedTextColor.RED));
            return;
        }
        PathNetwork.Node node = plugin.network().node(dest.node);
        World w = node == null ? null : Bukkit.getWorld(node.world);
        if (w == null) { plugin.say(p, Component.text("That destination's road is gone.", NamedTextColor.RED)); return; }

        // The far end is usually unloaded. Load it in the background so the trip doesn't stall the server.
        warping.add(id);
        w.getChunksAtAsync((node.x - 2) >> 4, (node.z - 2) >> 4, (node.x + 2) >> 4, (node.z + 2) >> 4, true, () -> depart(p, w, node, dest));
    }

    private void depart(Player p, World w, PathNetwork.Node node, PathNetwork.LinkedSign dest) {
        UUID id = p.getUniqueId();
        if (!p.isOnline() || p.isDead()) { warping.remove(id); return; }
        Location target = safeSpot(w, node, dest);
        if (target == null) {
            warping.remove(id);
            plugin.say(p, Component.text("Can't travel there - the destination isn't safe to stand in.", NamedTextColor.RED));
            return;
        }
        p.addPotionEffect(new PotionEffect(PotionEffectType.BLINDNESS, 40, 0, false, false, false));
        p.playSound(p.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_RESONATE, 1f, 0.8f);
        if (plugin.settings().teleportParticles) p.getWorld().spawnParticle(Particle.REVERSE_PORTAL, p.getLocation().add(0, 1, 0), 40, 0.4, 0.8, 0.4, 0.05);
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            warping.remove(id);
            if (!p.isOnline() || p.isDead()) return;
            target.setYaw(p.getLocation().getYaw());
            target.setPitch(p.getLocation().getPitch());
            Entity mount = p.getVehicle();
            if (mount instanceof AbstractHorse horse) {
                horse.eject();
                horse.teleport(target);
                p.teleport(target);
                Bukkit.getScheduler().runTaskLater(plugin, () -> { if (p.isOnline() && horse.isValid()) horse.addPassenger(p); }, 2L);
            } else {
                p.teleport(target);
            }
            fatigueUntil.put(id, System.currentTimeMillis() + plugin.settings().fatigueSeconds * 1000L);
            p.playSound(target, Sound.ENTITY_ENDERMAN_TELEPORT, 0.6f, 1.2f);
            if (plugin.settings().teleportParticles) w.spawnParticle(Particle.END_ROD, target.clone().add(0, 1, 0), 30, 0.4, 0.8, 0.4, 0.02);
            plugin.bar(p, Component.text("Arrived at " + dest.name, NamedTextColor.GOLD));
        }, 20L);
    }

    private static final int[][] ARRIVAL_OFFSETS = {{0, 0}, {1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {-1, -1}, {1, -1}, {-1, 1}, {2, 0}, {-2, 0}, {0, 2}, {0, -2}};
    private static final Set<Material> UNSAFE = EnumSet.of(Material.MAGMA_BLOCK, Material.CAMPFIRE, Material.SOUL_CAMPFIRE, Material.CACTUS,
            Material.FIRE, Material.SOUL_FIRE, Material.POWDER_SNOW, Material.SWEET_BERRY_BUSH, Material.WITHER_ROSE);

    /**
     * A spot on the road near the destination marker where a player can stand.
     * Tries every height at the marker itself before stepping sideways, because markers on slabs,
     * carpets and dirt paths sit inside the road block rather than above it.
     */
    static Location safeSpot(World w, PathNetwork.Node node, PathNetwork.LinkedSign sign) {
        for (int[] o : ARRIVAL_OFFSETS) {
            int x = node.x + o[0], z = node.z + o[1];
            if (sign != null && x == sign.x && z == sign.z) continue;
            for (int dy : new int[]{0, 1, 2, -1}) {
                Block feet = w.getBlockAt(x, node.y + dy, z), head = feet.getRelative(0, 1, 0), ground = feet.getRelative(0, -1, 0);
                if (!feet.isPassable() || !head.isPassable() || feet.isLiquid() || head.isLiquid() || ground.isPassable()) continue;
                if (UNSAFE.contains(feet.getType()) || UNSAFE.contains(head.getType()) || UNSAFE.contains(ground.getType())) continue;
                double top = 0;               // how high the ground block really is: slab 0.5, carpet 0.06, fence 1.5
                for (BoundingBox box : ground.getCollisionShape().getBoundingBoxes()) top = Math.max(top, box.getMaxY());
                return new Location(w, x + 0.5, ground.getY() + top, z + 0.5);
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ sign linking

    public void openLinkMenu(Player p, Block signBlock, String nameOnSign) {
        PathNetwork net = plugin.network();
        Settings s = plugin.settings();
        String w = signBlock.getWorld().getName();
        PathNetwork.LinkedSign existing = net.sign(w, signBlock.getX(), signBlock.getY(), signBlock.getZ());
        if (existing != null && !canEdit(p, existing)) {
            plugin.say(p, Component.text("Only " + existing.ownerName + " can change this sign.", NamedTextColor.RED));
            return;
        }
        PathNetwork.Node node = existing != null ? net.node(existing.node)
                : net.nearest(w, signBlock.getX() + 0.5, signBlock.getY(), signBlock.getZ() + 0.5, s.signLinkDistance);
        if (node == null) {
            plugin.say(p, Component.text("Put the sign within " + s.signLinkDistance + " blocks of a charted road to link it.", NamedTextColor.RED));
            return;
        }
        String name = nameOnSign == null || nameOnSign.isBlank() ? (existing != null ? existing.name : "Travel Destination") : nameOnSign.trim();
        ItemStack off = p.getInventory().getItemInOffHand();
        String icon = off.getType().isAir() ? (existing != null ? existing.icon : signItem(signBlock.getType())) : off.getType().name();

        Menu m = new Menu(3, Component.text(existing == null ? "Link this sign" : "Edit destination", ROAD));
        m.set(4, Fmt.item(Material.NAME_TAG, Component.text(name, NamedTextColor.GOLD),
                "Name comes from the sign's first line.", "Icon: " + icon.toLowerCase(Locale.ROOT).replace('_', ' '),
                "(hold an item in your off hand to use it as the icon)"), null);
        m.set(11, Fmt.item(Material.LODESTONE, Component.text("Destination", NamedTextColor.GREEN),
                "Everyone on this road can travel here."), pl -> link(pl, signBlock, node, name, icon, PathNetwork.SignType.DESTINATION, existing));
        m.set(13, Fmt.item(Material.ENDER_EYE, Component.text("Private", NamedTextColor.LIGHT_PURPLE),
                "Only you can travel here."), pl -> link(pl, signBlock, node, name, icon, PathNetwork.SignType.PRIVATE, existing));
        m.set(15, Fmt.item(Material.COMPASS, Component.text("Access point", NamedTextColor.AQUA),
                "Opens the travel map but isn't a destination itself."), pl -> link(pl, signBlock, node, name, icon, PathNetwork.SignType.ACCESS, existing));
        if (existing != null) {
            m.set(22, Fmt.item(Material.BARRIER, Component.text("Unlink sign", NamedTextColor.RED), "Remove this sign from the road."), pl -> {
                pl.closeInventory();
                net.removeSign(w, signBlock.getX(), signBlock.getY(), signBlock.getZ());
                plugin.say(pl, Component.text("Sign unlinked.", NamedTextColor.YELLOW));
            });
        }
        m.open(p);
    }

    private void link(Player p, Block b, PathNetwork.Node node, String name, String icon, PathNetwork.SignType type, PathNetwork.LinkedSign existing) {
        p.closeInventory();
        PathNetwork.LinkedSign s = existing != null ? existing : new PathNetwork.LinkedSign();
        s.world = b.getWorld().getName(); s.x = b.getX(); s.y = b.getY(); s.z = b.getZ();
        s.node = node.id; s.name = name; s.type = type; s.icon = icon;
        if (existing == null) { s.owner = p.getUniqueId().toString(); s.ownerName = p.getName(); }
        plugin.network().putSign(s);
        p.playSound(b.getLocation(), Sound.BLOCK_NOTE_BLOCK_CHIME, 1f, 1.5f);
        String what = switch (type) { case DESTINATION -> "destination"; case PRIVATE -> "private destination"; case ACCESS -> "access point"; };
        plugin.say(p, Component.text("Linked \"" + name + "\" as a " + what + ". Left-click the sign to open the travel map.", NamedTextColor.GREEN));
    }

    /**
     * Link a sign as a public destination without a menu (used when charting sign to sign).
     * Keeps an existing link as it is. Returns the destination name, or null if no road is close enough.
     */
    public String autoLink(Player p, Block b, String nameOnSign) {
        ItemStack off = p.getInventory().getItemInOffHand();
        String icon = off.getType().isAir() || b == null ? null : off.getType().name();
        String name = autoLink(b, nameOnSign, p.getUniqueId(), p.getName(), icon);
        if (name != null) p.playSound(b.getLocation(), Sound.BLOCK_NOTE_BLOCK_CHIME, 1f, 1.5f);
        return name;
    }

    /** The linking rules without a player (also used by the self-test). */
    String autoLink(Block b, String nameOnSign, UUID owner, String ownerName, String icon) {
        if (b == null || !org.bukkit.Tag.ALL_SIGNS.isTagged(b.getType())) return null;
        PathNetwork net = plugin.network();
        String w = b.getWorld().getName();
        PathNetwork.LinkedSign existing = net.sign(w, b.getX(), b.getY(), b.getZ());
        if (existing != null && net.node(existing.node) != null) return existing.name;
        PathNetwork.Node node = net.nearest(w, b.getX() + 0.5, b.getY(), b.getZ() + 0.5, plugin.settings().signLinkDistance);
        if (node == null) return null;
        PathNetwork.LinkedSign s = new PathNetwork.LinkedSign();
        s.world = w; s.x = b.getX(); s.y = b.getY(); s.z = b.getZ();
        s.node = node.id;
        s.name = nameOnSign == null || nameOnSign.isBlank() ? "Travel Destination" : nameOnSign.trim();
        s.type = PathNetwork.SignType.DESTINATION;
        s.icon = icon != null ? icon : signItem(b.getType());
        s.owner = owner.toString();
        s.ownerName = ownerName;
        net.putSign(s);
        return s.name;
    }

    public boolean canEdit(Player p, PathNetwork.LinkedSign s) {
        return p.getUniqueId().toString().equals(s.owner) || p.hasPermission("via.admin");
    }

    static String signItem(Material signBlock) {
        String n = signBlock.name().replace("_WALL_HANGING_SIGN", "_HANGING_SIGN").replace("_WALL_SIGN", "_SIGN");
        Material m = Material.matchMaterial(n);
        return m != null && m.isItem() ? m.name() : "OAK_SIGN";
    }

    // ------------------------------------------------------------------ charting map menu

    public void openMapMenu(Player p) {
        Settings s = plugin.settings();
        PathNetwork net = plugin.network();
        Location l = p.getLocation();
        PathNetwork.Node near = net.nearest(l.getWorld().getName(), l.getX(), l.getY(), l.getZ(), s.utilityDistance);
        Menu m = new Menu(3, Component.text("Charting Map", ROAD));
        m.set(10, Fmt.item(Material.FILLED_MAP, Component.text(near == null ? "Start charting" : "Continue charting", NamedTextColor.GREEN),
                near == null ? "Chart a new road from here." : "Branch off the road you're standing on.",
                "Tip: plain right-click with the map does this too."), pl -> { pl.closeInventory(); plugin.charting().start(pl); });
        if (near != null && s.remoteMap) {
            m.set(12, Fmt.item(Material.COMPASS, Component.text("Open travel map", NamedTextColor.GOLD), "Travel from right here on the road."),
                    pl -> { pl.closeInventory(); openTravelMap(pl, near.id, null); });
        }
        m.set(14, Fmt.item(Material.SHEARS, Component.text("Cut the road", NamedTextColor.RED),
                near == null ? "Stand on a road to use this." : "Split it at the marker nearest you."),
                near == null ? null : pl -> confirm(pl, "Cut the road here?", () -> sever(pl, near.id)));
        m.set(15, Fmt.item(Material.LAVA_BUCKET, Component.text("Remove this stretch", NamedTextColor.RED),
                near == null ? "Stand on a road to use this." : "Delete the road from here up to the", "next junction or road end."),
                near == null ? null : pl -> confirm(pl, "Delete this whole stretch?", () -> removeBranch(pl, near.id)));
        m.set(16, Fmt.item(Material.WRITTEN_BOOK, Component.text("Tutorial", NamedTextColor.AQUA), "How roads and travel signs work."),
                pl -> { pl.closeInventory(); pl.openBook(tutorial()); });
        m.open(p);
    }

    private void confirm(Player p, String question, Runnable yes) {
        Menu m = new Menu(1, Component.text(question, NamedTextColor.RED));
        m.set(3, Fmt.item(Material.LIME_CONCRETE, Component.text("Yes", NamedTextColor.GREEN)), pl -> { pl.closeInventory(); yes.run(); });
        m.set(5, Fmt.item(Material.RED_CONCRETE, Component.text("No", NamedTextColor.RED)), Player::closeInventory);
        m.open(p);
    }

    /**
     * Roads belong to whoever charted them. Someone else's road can't be cut, and neither can a road
     * that would take another player's travel sign with it. Unowned roads (charted before 1.3) are open to all.
     */
    boolean mayRemove(UUID who, boolean admin, Set<Integer> nodeIds) {
        if (admin || !plugin.settings().protectRoads) return true;
        PathNetwork net = plugin.network();
        for (int id : nodeIds) {
            PathNetwork.Node n = net.node(id);
            if (n != null && n.owner != null && !n.owner.equals(who.toString())) return false;
        }
        for (PathNetwork.LinkedSign s : net.signs()) if (nodeIds.contains(s.node) && !who.toString().equals(s.owner)) return false;
        return true;
    }

    private boolean refuseRemoval(Player p, Set<Integer> nodeIds) {
        if (mayRemove(p.getUniqueId(), p.hasPermission("via.admin"), nodeIds)) return false;
        plugin.say(p, Component.text("Part of this road, or a sign on it, belongs to someone else.", NamedTextColor.RED));
        return true;
    }

    void sever(Player p, int nodeId) {
        if (refuseRemoval(p, Set.of(nodeId))) return;
        List<PathNetwork.LinkedSign> lost = plugin.network().removeNode(nodeId);
        plugin.say(p, Component.text("Road cut here" + (lost.isEmpty() ? "." : " - " + lost.size() + " sign(s) unlinked."), NamedTextColor.YELLOW));
    }

    void removeBranch(Player p, int nodeId) {
        Set<Integer> branch = plugin.network().branch(nodeId);
        if (refuseRemoval(p, branch)) return;
        int signs = 0;
        for (int id : branch) signs += plugin.network().removeNode(id).size();
        plugin.say(p, Component.text("Removed " + branch.size() + " road markers" + (signs > 0 ? " and unlinked " + signs + " sign(s)." : "."), NamedTextColor.YELLOW));
    }

    // ------------------------------------------------------------------ tutorial

    /** First page: what this is, plus a clickable link to the animated guide. */
    private Component guidePage() {
        Component page = Component.text("Via Indignata\n\nFast travel - but only along roads you actually built.\n\nCraft a Charting Map: an empty map and a compass.\n\n");
        String url = plugin.settings().guideUrl;
        if (url == null || url.isBlank()) return page;
        return page.append(guideLink(url));
    }

    static Component guideLink(String url) {
        return Component.text("[Watch the animated guide]", NamedTextColor.DARK_BLUE)
                .decoration(TextDecoration.UNDERLINED, true)
                .clickEvent(ClickEvent.openUrl(url))
                .hoverEvent(HoverEvent.showText(Component.text("Opens in your browser")));
    }

    public ItemStack tutorial() {
        ItemStack book = new ItemStack(Material.WRITTEN_BOOK);
        BookMeta meta = (BookMeta) book.getItemMeta();
        meta.title(Component.text("Via Indignata"));
        meta.author(Component.text("The road builders"));
        int pct = (int) Math.round(plugin.settings().qualityThreshold * 100);
        int area = plugin.settings().checkRadius * 2 + 1;
        meta.addPages(
                guidePage(),
                Component.text("1. Sign to sign\n\nPut a sign at each end of your road. Write each place's name on line 1.\n\nHold the map and right-click the first sign. Walk the road. Right-click the sign at the other end.\n\nBoth signs are linked."),
                Component.text("2. Travel\n\nLeft-click a linked sign and pick where to go.\n\nAfter a trip you're tired for a few seconds.\n\nWalking on a road makes you faster."),
                Component.text("3. What counts as road\n\nAt least " + pct + "% of the " + area + "x" + area + " area under you must be built: paths, bricks, planks, slabs, stairs, concrete, cobble, gravel...\n\nGrass and dirt don't count."),
                Component.text("4. Extras\n\nSneak + right-click a sign to make it Private or an Access point, or unlink it.\n\nStart from a sign that's already on a road to branch off.\n\nSneak + right-click while charting cancels."));
        book.setItemMeta(meta);
        return book;
    }
}
