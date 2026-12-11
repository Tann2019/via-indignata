package shrub.via;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.command.CommandSender;

import java.io.File;
import java.util.*;

/**
 * /via selftest - builds a test road high in the sky of the first world, runs the
 * real charting, linking, travel and editing code against it, prints PASS/FAIL,
 * then removes everything it made. Only for test worlds (admin.allow-selftest).
 */
final class SelfTest {
    private final ViaPlugin plugin;
    private CommandSender out;
    private int pass, fail;
    private final List<Block> built = new ArrayList<>();

    SelfTest(ViaPlugin plugin) { this.plugin = plugin; }

    private void check(String what, boolean ok, String detail) {
        if (ok) pass++; else fail++;
        out.sendMessage((ok ? "PASS " : "FAIL ") + what + (detail == null ? "" : "  (" + detail + ")"));
    }

    private void set(World w, int x, int y, int z, Material m) {
        Block b = w.getBlockAt(x, y, z);
        b.setType(m, false);
        built.add(b);
    }

    void run(CommandSender sender) {
        out = sender;
        World w = Bukkit.getWorlds().get(0);
        PathNetwork net = plugin.network();
        Charting ch = plugin.charting();
        Travel tr = plugin.travel();
        int ox = w.getSpawnLocation().getBlockX() + 300, oz = w.getSpawnLocation().getBlockZ() + 300, y = 250;
        for (int cx = (ox - 16) >> 4; cx <= (ox + 80) >> 4; cx++)
            for (int cz = (oz - 32) >> 4; cz <= (oz + 32) >> 4; cz++) w.getChunkAt(cx, cz).load(true);
        try {
            // Platform of plain stone (natural), a 3-wide stone-brick road 40 long along +x,
            // and a branch road 20 long along +z from x = ox + 20.
            for (int x = ox - 4; x <= ox + 64; x++)
                for (int z = oz - 4; z <= oz + 28; z++) set(w, x, y - 1, z, Material.STONE);
            for (int x = ox; x <= ox + 40; x++)
                for (int dz = -1; dz <= 1; dz++) set(w, x, y - 1, oz + dz, Material.STONE_BRICKS);
            for (int z = oz; z <= oz + 22; z++)
                for (int dx = -1; dx <= 1; dx++) set(w, ox + 20 + dx, y - 1, z, Material.STONE_BRICKS);

            Settings s = plugin.settings();
            check("road counts as infrastructure", s.quality(new Location(w, ox + 10.5, y, oz + 0.5)) >= s.qualityThreshold,
                    String.format("quality %.2f", s.quality(new Location(w, ox + 10.5, y, oz + 0.5))));
            for (Material m : List.of(Material.OAK_STAIRS, Material.SMOOTH_STONE, Material.STONE_BRICKS, Material.DIRT_PATH, Material.SPRUCE_PLANKS, Material.RED_CARPET,
                    Material.POWERED_RAIL, Material.GRAVEL, Material.DEEPSLATE_TILES, Material.WHITE_CONCRETE, Material.COBBLESTONE_WALL, Material.NETHER_BRICK_FENCE))
                check(m.getKey().getKey() + " counts as road", s.isInfrastructure(m), null);
            for (Material m : List.of(Material.GRASS_BLOCK, Material.DIRT, Material.STONE, Material.SAND, Material.SNOW_BLOCK, Material.OAK_LEAVES, Material.WATER, Material.AIR))
                check(m.getKey().getKey() + " doesn't", !s.isInfrastructure(m), null);
            check("plain stone is underdeveloped", s.quality(new Location(w, ox + 55.5, y, oz + 0.5)) < s.qualityThreshold, null);

            // 1. chart the main road by "walking" it block by block
            Charting.Session main = new Charting.Session(w.getName(), UUID.randomUUID());
            Charting.Step first = ch.step(main, new Location(w, ox + 0.5, y, oz + 0.5));
            check("first marker placed at road start", first == Charting.Step.PLACED, String.valueOf(first));
            Set<Charting.Step> seen = EnumSet.noneOf(Charting.Step.class);
            for (int x = ox + 1; x <= ox + 40; x++) seen.add(ch.step(main, new Location(w, x + 0.5, y, oz + 0.5)));
            int mainNodes = main.placed.size();
            check("markers every " + s.nodeMin + "-" + s.nodeMax + " blocks along 40 m", mainNodes >= 40 / s.nodeMax && mainNodes <= 40 / s.nodeMin + 2,
                    mainNodes + " markers, " + Fmt.distance(main.distance));
            Charting.Step off = ch.step(main, new Location(w, ox + 46.5, y, oz + 0.5));
            check("walking onto plain stone is refused", off == Charting.Step.UNDERDEVELOPED, String.valueOf(off));
            int endA = main.placed.get(0), endB = main.lastNode;

            // 2. branch off the middle of the road
            PathNetwork.Node mid = net.nearest(w.getName(), ox + 20.5, y, oz + 0.5, s.utilityDistance);
            check("found a marker in the middle to branch from", mid != null, null);
            Charting.Session branch = new Charting.Session(w.getName(), UUID.randomUUID());
            branch.lastNode = mid.id;
            branch.startedOn = mid.id;
            for (int z = oz + 1; z <= oz + 22; z++) ch.step(branch, new Location(w, ox + 20.5, y, z + 0.5));
            check("branch markers placed", branch.placed.size() >= 2, branch.placed.size() + " markers");
            check("middle marker is now a junction", net.node(mid.id).links.size() >= 3, net.node(mid.id).links.size() + " links");
            Charting.Step tooFar = ch.step(branch, new Location(w, ox + 20.5, y, oz + 22 + s.nodeMax + 6.5));
            check("jumping far from the road is refused", tooFar == Charting.Step.TOO_FAR || tooFar == Charting.Step.UNDERDEVELOPED, String.valueOf(tooFar));
            int endC = branch.lastNode;

            // 3. travel signs at all three ends
            UUID owner = UUID.randomUUID(), stranger = UUID.randomUUID();
            PathNetwork.LinkedSign a = sign(w, net.node(endA), "West Gate", PathNetwork.SignType.DESTINATION, owner);
            PathNetwork.LinkedSign b = sign(w, net.node(endB), "East Market", PathNetwork.SignType.DESTINATION, owner);
            PathNetwork.LinkedSign c = sign(w, net.node(endC), "Secret Base", PathNetwork.SignType.PRIVATE, owner);
            check("signs link to nearby markers", a != null && b != null && c != null, null);

            Map<Integer, Double> dist = net.roadDistances(a.node);
            List<PathNetwork.LinkedSign> ownerSees = tr.destinations(owner, a.node, a, dist);
            List<PathNetwork.LinkedSign> strangerSees = tr.destinations(stranger, a.node, a, dist);
            check("owner sees both other destinations", ownerSees.size() == 2, names(ownerSees));
            check("others can't see the private one", strangerSees.size() == 1 && strangerSees.get(0).name.equals("East Market"), names(strangerSees));
            double toB = dist.getOrDefault(b.node, -1.0), toC = dist.getOrDefault(c.node, -1.0);
            check("distance along the road West Gate -> East Market ~40 m", toB > 34 && toB < 46, Fmt.distance(toB));
            check("distance via the junction to Secret Base ~40 m", toC > 34 && toC < 50, Fmt.distance(toC));
            boolean nearestFirst = true;
            for (int i = 1; i < ownerSees.size(); i++)
                if (dist.get(ownerSees.get(i - 1).node) > dist.get(ownerSees.get(i).node) + 1e-9) nearestFirst = false;
            check("destinations listed nearest first", nearestFirst, names(ownerSees));

            Location spot = Travel.safeSpot(w, net.node(b.node), b);
            check("safe arrival spot on the road", spot != null && spot.getBlock().isPassable()
                    && spot.clone().add(0, -1, 0).getBlock().getType() == Material.STONE_BRICKS, String.valueOf(spot));

            // 3b. sign-to-sign linking (what right-clicking the start and end signs does)
            Block startSign = w.getBlockAt(net.node(endA).x, y, net.node(endA).z - 2);
            startSign.setType(Material.SPRUCE_SIGN, false);
            built.add(startSign);
            Block farSign = w.getBlockAt(ox + 20, y, oz + 12);       // on the platform, far from the main road...
            farSign.setType(Material.OAK_SIGN, false);
            built.add(farSign);
            String linkedName = tr.autoLink(startSign, "North Gate", owner, "test", null);
            PathNetwork.LinkedSign ns = net.sign(w.getName(), startSign.getX(), startSign.getY(), startSign.getZ());
            check("sign at the road start links itself", "North Gate".equals(linkedName) && ns != null && ns.type == PathNetwork.SignType.DESTINATION,
                    linkedName + ", icon " + (ns == null ? "-" : ns.icon));
            check("relinking keeps the existing link", "North Gate".equals(tr.autoLink(startSign, "Other Name", stranger, "x", null)), null);
            String farName = tr.autoLink(farSign, "Too Far", owner, "test", null);
            check("a sign near the branch road links to the branch", farName != null, String.valueOf(farName));
            Block noRoad = w.getBlockAt(ox + 60, y, oz + 25);
            noRoad.setType(Material.OAK_SIGN, false);
            built.add(noRoad);
            check("a sign far from any road is refused", tr.autoLink(noRoad, "Nowhere", owner, "test", null) == null, null);
            for (Block sb : List.of(startSign, farSign)) net.removeSign(w.getName(), sb.getX(), sb.getY(), sb.getZ());

            // 3c. arriving on roads whose surface isn't a full block
            int[][] surfaces = {{55, 0}, {55, 8}, {55, 16}};
            Material[] mats = {Material.STONE_SLAB, Material.RED_CARPET, Material.DIRT_PATH};
            double[] tops = {0.5, 0.0625, 0.9375};
            for (int i = 0; i < mats.length; i++) {
                int sx = ox + surfaces[i][0], sz = oz + surfaces[i][1], sy = mats[i] == Material.DIRT_PATH ? y - 1 : y;
                for (int dx = -2; dx <= 2; dx++) for (int dz = -2; dz <= 2; dz++) set(w, sx + dx, sy, sz + dz, mats[i]);
                Location at = Travel.safeSpot(w, new PathNetwork.Node(-1, w.getName(), sx, sy, sz), null);
                check("arrive on top of " + mats[i].getKey().getKey(), at != null && at.getBlockX() == sx && at.getBlockZ() == sz
                        && Math.abs(at.getY() - (sy + tops[i])) < 1e-6, at == null ? "no spot" : "y " + (at.getY() - sy));
            }
            set(w, ox + 62, y, oz + 25, Material.POWDER_SNOW);
            Location snow = Travel.safeSpot(w, new PathNetwork.Node(-1, w.getName(), ox + 62, y, oz + 25), null);
            check("never arrive inside powder snow", snow != null && snow.getBlock().getType() != Material.POWDER_SNOW, null);

            // 3d. who may change what
            Set<Integer> branchIds = net.branch(endC);
            check("markers remember who charted them", net.node(endC).owner != null && net.node(endC).owner.equals(branch.owner), null);
            check("strangers can't remove the branch", !tr.mayRemove(stranger, false, branchIds), null);
            check("the builder can't take someone else's sign with it", !tr.mayRemove(UUID.fromString(branch.owner), false, branchIds), null);
            check("admins can remove it", tr.mayRemove(stranger, true, branchIds), null);
            check("the block under a sign is protected", plugin.signHeldBy(w.getBlockAt(c.x, c.y - 1, c.z)) == c, null);
            check("the block beside it isn't", plugin.signHeldBy(w.getBlockAt(c.x + 1, c.y, c.z)) == null, null);

            // 4. saving and loading
            File tmp = new File(plugin.getDataFolder(), "selftest-roads.json");
            PathNetwork copy = new PathNetwork(tmp);
            for (PathNetwork.Node n : net.nodes()) {
                PathNetwork.Node nn = copy.addNode(n.world, n.x, n.y, n.z);
                nn.links.addAll(n.links);
            }
            copy.save();
            PathNetwork back = new PathNetwork(tmp);
            back.load();
            check("road network saves and loads", back.nodes().size() == net.nodes().size(), back.nodes().size() + " markers");
            PathNetwork.Snapshot older = copy.snapshot();
            copy.addNode(w.getName(), 0, 0, 0);
            copy.write(copy.snapshot());
            copy.write(older);
            PathNetwork latest = new PathNetwork(tmp);
            latest.load();
            check("a late background save can't undo a newer one", latest.nodes().size() == back.nodes().size() + 1, null);
            tmp.delete();

            // 5. remove the branch, then sever the main road
            int before = net.nodes().size();
            Set<Integer> br = net.branch(endC);
            for (int id : br) net.removeNode(id);
            check("remove branch deletes the side road up to the junction", br.size() == branch.placed.size() && net.node(mid.id) != null,
                    br.size() + " removed of " + branch.placed.size());
            check("removing the branch unlinked its sign", net.sign(c.world, c.x, c.y, c.z) == null, null);
            check("marker count dropped", net.nodes().size() == before - br.size(), null);
            net.removeNode(mid.id);
            check("severing splits the road", !net.component(a.node).contains(b.node), null);
            check("severed road has no route", tr.destinations(owner, a.node, a, net.roadDistances(a.node)).isEmpty(), null);

            // clean up the test road and its signs
            for (PathNetwork.LinkedSign sg : List.of(a, b, c)) net.removeSign(sg.world, sg.x, sg.y, sg.z);
            for (int id : new ArrayList<>(main.placed)) net.removeNode(id);
            for (int id : new ArrayList<>(branch.placed)) net.removeNode(id);
            check("test leaves no markers behind", net.nodes().stream().noneMatch(n -> Math.abs(n.x - ox) < 100 && n.y == y && Math.abs(n.z - oz) < 100), null);
        } catch (Exception e) {
            fail++;
            out.sendMessage("FAIL exception: " + e);
            e.printStackTrace();
        } finally {
            for (Block b : built) b.setType(Material.AIR, false);
            out.sendMessage("SELFTEST DONE: " + pass + " passed, " + fail + " failed");
        }
    }

    private PathNetwork.LinkedSign sign(World w, PathNetwork.Node n, String name, PathNetwork.SignType type, UUID owner) {
        // a standing sign two blocks beside the road end, like a player would place it
        Block b = w.getBlockAt(n.x, n.y, n.z + 2);
        b.setType(Material.OAK_SIGN, false);
        built.add(b);
        PathNetwork.Node near = plugin.network().nearest(w.getName(), b.getX() + 0.5, b.getY(), b.getZ() + 0.5, plugin.settings().signLinkDistance);
        if (near == null) return null;
        PathNetwork.LinkedSign s = new PathNetwork.LinkedSign();
        s.world = w.getName(); s.x = b.getX(); s.y = b.getY(); s.z = b.getZ();
        s.node = near.id; s.name = name; s.type = type; s.owner = owner.toString(); s.ownerName = "test"; s.icon = "OAK_SIGN";
        plugin.network().putSign(s);
        return s;
    }

    private static String names(List<PathNetwork.LinkedSign> l) {
        StringBuilder sb = new StringBuilder();
        for (PathNetwork.LinkedSign s : l) sb.append(sb.length() > 0 ? ", " : "").append(s.name);
        return sb.toString();
    }
}
