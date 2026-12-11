package shrub.via;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.entity.Player;

import java.util.*;

/** Walking a road with the Charting Map: lays nodes, joins networks, finishes or cancels. */
public final class Charting {

    public static final class Session {
        final String world;
        final String owner;            // UUID of the player charting
        Integer lastNode;              // null until the first node is placed
        final List<Integer> placed = new ArrayList<>();   // nodes created by this session
        Integer startedOn;             // existing node we continued from, if any
        double distance;
        long lastWarnTick;
        org.bukkit.block.Block startSign;      // sign this road was started from, linked on finish
        String startSignName;

        Session(String world, UUID owner) { this.world = world; this.owner = owner.toString(); }
    }

    private final ViaPlugin plugin;
    private final Map<UUID, Session> sessions = new HashMap<>();

    public Charting(ViaPlugin plugin) { this.plugin = plugin; }

    public boolean isCharting(Player p) { return sessions.containsKey(p.getUniqueId()); }

    public Session session(Player p) { return sessions.get(p.getUniqueId()); }

    // ------------------------------------------------------------------ start / finish / cancel

    private boolean refusedHere(Player p) {
        if (!plugin.settings().invalidWorlds.contains(p.getWorld().getName())) return false;
        plugin.bar(p, Component.text("Charting in this dimension isn't allowed", NamedTextColor.RED));
        return true;
    }

    public void start(Player p) {
        if (refusedHere(p)) return;
        Settings s = plugin.settings();
        Session ses = new Session(p.getWorld().getName(), p.getUniqueId());
        sessions.put(p.getUniqueId(), ses);
        Location l = p.getLocation();
        PathNetwork.Node near = plugin.network().nearest(ses.world, l.getX(), l.getY(), l.getZ(), s.utilityDistance);
        if (near != null) {
            ses.lastNode = near.id;
            ses.startedOn = near.id;
            plugin.say(p, Component.text("Continuing from the road here.", NamedTextColor.GREEN));
        } else {
            tryPlace(p, ses, true);
        }
        p.playSound(p.getLocation(), Sound.UI_CARTOGRAPHY_TABLE_TAKE_RESULT, 1f, 1f);
        plugin.say(p, Component.text("Started charting. Walk your road and right-click the sign at the other end (or the air) to finish. Sneak + right-click cancels.", NamedTextColor.GOLD));
    }

    /** Right-click a sign with the map: start a road here (or branch from the road it's already on). */
    public void startFromSign(Player p, org.bukkit.block.Block sign, String name) {
        PathNetwork.LinkedSign linked = plugin.network().sign(sign.getWorld().getName(), sign.getX(), sign.getY(), sign.getZ());
        if (linked != null && plugin.network().node(linked.node) != null) {
            if (refusedHere(p)) return;
            Session ses = new Session(p.getWorld().getName(), p.getUniqueId());
            ses.lastNode = linked.node;
            ses.startedOn = linked.node;
            sessions.put(p.getUniqueId(), ses);
            p.playSound(p.getLocation(), Sound.UI_CARTOGRAPHY_TABLE_TAKE_RESULT, 1f, 1f);
            plugin.say(p, Component.text("Charting a new road from \"" + linked.name + "\". Walk to the next sign and right-click it.", NamedTextColor.GOLD));
            return;
        }
        start(p);
        Session ses = sessions.get(p.getUniqueId());
        if (ses == null) return;
        ses.startSign = sign;
        ses.startSignName = name;
    }

    /** Right-click the destination sign while charting: finish and link both ends. */
    public void finishAtSign(Player p, org.bukkit.block.Block sign, String name) {
        Session ses = sessions.get(p.getUniqueId());
        if (ses == null) return;
        org.bukkit.block.Block startSign = ses.startSign;
        String startName = ses.startSignName;
        if (!finish(p)) return;
        Travel tr = plugin.travel();
        String a = startSign != null ? tr.autoLink(p, startSign, startName) : null;
        String b = tr.autoLink(p, sign, name);
        if (b == null) {
            plugin.say(p, Component.text("The road is saved, but that sign is more than " + plugin.settings().signLinkDistance
                    + " blocks from it. Move the sign closer and right-click it with the map.", NamedTextColor.YELLOW));
            return;
        }
        plugin.say(p, Component.text((a != null ? "\"" + a + "\" and \"" + b + "\" are" : "\"" + b + "\" is") + " linked. Left-click a sign to travel.", NamedTextColor.GREEN));
    }

    public boolean finish(Player p) {
        Session ses = sessions.remove(p.getUniqueId());
        if (ses == null) return false;
        PathNetwork net = plugin.network();
        Location l = p.getLocation();
        // Join another road if we finish next to one.
        if (ses.lastNode != null) {
            PathNetwork.Node last = net.node(ses.lastNode);
            PathNetwork.Node near = net.nearest(ses.world, l.getX(), l.getY(), l.getZ(), plugin.settings().utilityDistance);
            if (near != null && last != null && near.id != last.id && !ses.placed.contains(near.id)) {
                ses.distance += last.dist(near);
                net.link(last, near);
                plugin.say(p, Component.text("Joined the road here.", NamedTextColor.GREEN));
            }
        }
        int newNodes = ses.placed.size();
        boolean extendsRoad = ses.startedOn != null && newNodes >= 1;
        if (newNodes < 2 && !extendsRoad) {
            for (int id : ses.placed) net.removeNode(id);
            plugin.say(p, Component.text("Too short to be a road - nothing was charted. Walk at least " + (plugin.settings().nodeMin * 2) + " blocks of road.", NamedTextColor.RED));
            return false;
        }
        PathNetwork.Stats st = net.stats(p.getUniqueId());
        st.charted += ses.distance;
        net.markDirty();
        p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.7f, 1.4f);
        plugin.say(p, Component.text("Road charted: " + Fmt.distance(ses.distance) + ", " + newNodes + " markers.", NamedTextColor.GREEN));
        plugin.milestones(p, st);
        showRoad(p, ses.lastNode, 60);
        return true;
    }

    public void cancel(Player p) {
        Session ses = sessions.remove(p.getUniqueId());
        if (ses == null) return;
        for (int id : ses.placed) plugin.network().removeNode(id);
        p.playSound(p.getLocation(), Sound.ITEM_BOOK_PAGE_TURN, 1f, 0.8f);
        plugin.say(p, Component.text("Cancelled - that path wasn't saved.", NamedTextColor.YELLOW));
    }

    public void cancelAll() {
        for (UUID id : new ArrayList<>(sessions.keySet())) {
            Player p = plugin.getServer().getPlayer(id);
            if (p != null) cancel(p);
            else sessions.remove(id);
        }
    }

    public void forget(Player p) {
        Session ses = sessions.remove(p.getUniqueId());
        if (ses != null) for (int id : ses.placed) plugin.network().removeNode(id);
    }

    // ------------------------------------------------------------------ walking

    /** Called a few times a second for every charting player. */
    public void tick(Player p, long tick) {
        Session ses = sessions.get(p.getUniqueId());
        if (ses == null) return;
        if (!p.getWorld().getName().equals(ses.world)) {
            cancel(p);
            plugin.say(p, Component.text("Can't chart a road across dimensions.", NamedTextColor.RED));
            return;
        }
        if (!plugin.isChartingMap(p.getInventory().getItemInMainHand()) && !plugin.isChartingMap(p.getInventory().getItemInOffHand())) {
            plugin.bar(p, Component.text("Hold your Charting Map to keep charting", NamedTextColor.YELLOW));
            return;
        }
        tryPlace(p, ses, false);
        if (tick % 10 == 0) showRoad(p, ses.lastNode, 8);
    }

    public enum Step { TOO_CLOSE, UNDERDEVELOPED, TOO_FAR, PLACED, JOINED }

    /** The charting rules for one position (no messages). Used by players and the self-test. */
    Step step(Session ses, Location l) {
        Settings s = plugin.settings();
        PathNetwork net = plugin.network();
        PathNetwork.Node last = ses.lastNode == null ? null : net.node(ses.lastNode);
        double d = last == null ? Double.MAX_VALUE : Math.sqrt(last.distSq(ses.world, l.getX(), l.getY(), l.getZ()));
        if (last != null && d < s.nodeMin) return Step.TOO_CLOSE;
        if (s.quality(l) < s.qualityThreshold) return Step.UNDERDEVELOPED;
        if (last != null && d > s.nodeMax) return Step.TOO_FAR;
        // Don't stack a new node on top of an existing road's node: join it instead.
        PathNetwork.Node near = net.nearest(ses.world, l.getX(), l.getY(), l.getZ(), Math.max(1.5, s.nodeMin / 2.0));
        PathNetwork.Node n;
        Step result;
        if (near != null && !ses.placed.contains(near.id) && (last == null || near.id != last.id)) {
            n = near;
            result = Step.JOINED;
        } else {
            n = net.addNode(ses.world, l.getBlockX(), l.getBlockY(), l.getBlockZ());
            n.owner = ses.owner;
            ses.placed.add(n.id);
            result = Step.PLACED;
        }
        if (last != null) {
            ses.distance += last.dist(n);
            net.link(last, n);
        }
        ses.lastNode = n.id;
        return result;
    }

    private void tryPlace(Player p, Session ses, boolean first) {
        Settings s = plugin.settings();
        Location l = p.getLocation();
        // Mid-jump: wait for landing (checked server-side, not trusting the client).
        if (!p.isInsideVehicle() && l.clone().subtract(0, 0.2, 0).getBlock().isPassable()) return;
        Step r = step(ses, l);
        switch (r) {
            case TOO_CLOSE -> plugin.bar(p, Component.text("Charting... " + Fmt.distance(ses.distance), NamedTextColor.GOLD));
            case UNDERDEVELOPED -> {
                double q = s.quality(l);
                int good = (int) Math.round(q * s.areaSize()), need = (int) Math.ceil(s.qualityThreshold * s.areaSize());
                plugin.bar(p, Component.text("Not enough road here (" + good + " / " + need + " blocks)", NamedTextColor.RED));
            }
            case TOO_FAR -> {
                plugin.bar(p, Component.text("Too far off path - head back to the last marker", NamedTextColor.RED));
                PathNetwork.Node last = plugin.network().node(ses.lastNode);
                if (last != null) p.spawnParticle(Particle.END_ROD, last.x + 0.5, last.y + 1.2, last.z + 0.5, 6, 0.1, 0.4, 0.1, 0.01);
            }
            case PLACED, JOINED -> {
                PathNetwork.Node n = plugin.network().node(ses.lastNode);
                plugin.bar(p, r == Step.JOINED ? Component.text("Joined an existing road", NamedTextColor.GREEN)
                        : Component.text("Charting... " + Fmt.distance(ses.distance), NamedTextColor.GOLD));
                p.spawnParticle(Particle.HAPPY_VILLAGER, n.x + 0.5, n.y + 0.3, n.z + 0.5, 4, 0.2, 0.1, 0.2, 0);
                if (first) p.playSound(l, Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.8f, 1.2f);
            }
        }
    }

    /** Briefly draw the charted road near a node, for one player. */
    public void showRoad(Player p, Integer from, int maxNodes) {
        if (from == null) return;
        PathNetwork net = plugin.network();
        Deque<Integer> q = new ArrayDeque<>(List.of(from));
        Set<Integer> seen = new HashSet<>(q);
        int shown = 0;
        while (!q.isEmpty() && shown < maxNodes) {
            PathNetwork.Node n = net.node(q.poll());
            if (n == null) continue;
            shown++;
            p.spawnParticle(Particle.END_ROD, n.x + 0.5, n.y + 0.4, n.z + 0.5, 1, 0, 0, 0, 0);
            for (int o : n.links) if (seen.add(o)) q.add(o);
        }
    }
}
