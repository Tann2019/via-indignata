package shrub.via;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;

/**
 * All charted roads: nodes (points along a road), the links between them, and
 * the signs linked to nodes. Everything is kept in memory and saved as JSON.
 */
public final class PathNetwork {

    public static final class Node {
        public int id;
        public String world;
        public int x, y, z;
        public String owner;          // UUID of whoever charted it; null on roads from before 1.3
        public Set<Integer> links = new HashSet<>();

        Node() { }

        Node(int id, String world, int x, int y, int z) {
            this.id = id; this.world = world; this.x = x; this.y = y; this.z = z;
        }

        public double distSq(String w, double px, double py, double pz) {
            if (!world.equals(w)) return Double.MAX_VALUE;
            double dx = x + 0.5 - px, dy = y - py, dz = z + 0.5 - pz;
            return dx * dx + dy * dy + dz * dz;
        }

        public double dist(Node o) {
            double dx = x - o.x, dy = y - o.y, dz = z - o.z;
            return Math.sqrt(dx * dx + dy * dy + dz * dz);
        }
    }

    public enum SignType { DESTINATION, PRIVATE, ACCESS }

    public static final class LinkedSign {
        public String world;
        public int x, y, z;
        public int node;
        public String name;
        public SignType type = SignType.DESTINATION;
        public String owner;          // UUID
        public String ownerName;
        public String icon;           // Material name

        public String key() { return key(world, x, y, z); }

        static String key(String w, int x, int y, int z) { return w + ":" + x + ":" + y + ":" + z; }
    }

    public static final class Stats {
        public double charted;
        public double walked;
        public boolean chartedMilestone;
        public boolean walkedMilestone;
    }

    private static final class Saved {
        int nextId = 1;
        List<Node> nodes = new ArrayList<>();
        List<LinkedSign> signs = new ArrayList<>();
        Map<String, Stats> stats = new HashMap<>();
    }

    private final File file;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private int nextId = 1;
    private final Map<Integer, Node> nodes = new HashMap<>();
    private final Map<String, LinkedSign> signs = new HashMap<>();
    private final Map<String, Stats> stats = new HashMap<>();
    /** world -> chunk key -> node ids, for quick "nearest node" lookups. */
    private final Map<String, Map<Long, List<Integer>>> index = new HashMap<>();
    private volatile boolean dirty;
    private long snapshots;       // main thread only
    private long written;         // guarded by this

    public PathNetwork(File file) {
        this.file = file;
    }

    // ------------------------------------------------------------------ nodes

    public Node addNode(String world, int x, int y, int z) {
        Node n = new Node(nextId++, world, x, y, z);
        nodes.put(n.id, n);
        indexAdd(n);
        dirty = true;
        return n;
    }

    public Node node(int id) { return nodes.get(id); }

    public Collection<Node> nodes() { return nodes.values(); }

    public void link(Node a, Node b) {
        if (a == null || b == null || a.id == b.id) return;
        a.links.add(b.id);
        b.links.add(a.id);
        dirty = true;
    }

    /** Remove a node and anything linked to it; returns signs that lost their node. */
    public List<LinkedSign> removeNode(int id) {
        Node n = nodes.remove(id);
        List<LinkedSign> orphaned = new ArrayList<>();
        if (n == null) return orphaned;
        indexRemove(n);
        for (int other : n.links) {
            Node o = nodes.get(other);
            if (o != null) o.links.remove(id);
        }
        for (Iterator<LinkedSign> it = signs.values().iterator(); it.hasNext(); ) {
            LinkedSign s = it.next();
            if (s.node == id) { orphaned.add(s); it.remove(); }
        }
        dirty = true;
        return orphaned;
    }

    public Node nearest(String world, double x, double y, double z, double maxDist) {
        Map<Long, List<Integer>> w = index.get(world);
        if (w == null) return null;
        int r = (int) Math.ceil(maxDist / 16.0);
        int cx = (int) Math.floor(x) >> 4, cz = (int) Math.floor(z) >> 4;
        Node best = null;
        double bestD = maxDist * maxDist;
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                List<Integer> ids = w.get(chunkKey(cx + dx, cz + dz));
                if (ids == null) continue;
                for (int id : ids) {
                    Node n = nodes.get(id);
                    double d = n.distSq(world, x, y, z);
                    if (d <= bestD) { bestD = d; best = n; }
                }
            }
        }
        return best;
    }

    /** All nodes connected to start (its road network). */
    public Set<Integer> component(int start) {
        Set<Integer> seen = new HashSet<>();
        Deque<Integer> q = new ArrayDeque<>();
        if (!nodes.containsKey(start)) return seen;
        q.add(start);
        seen.add(start);
        while (!q.isEmpty()) {
            Node n = nodes.get(q.poll());
            for (int o : n.links) if (nodes.containsKey(o) && seen.add(o)) q.add(o);
        }
        return seen;
    }

    /** Distance along the road from start to every reachable node (Dijkstra). */
    public Map<Integer, Double> roadDistances(int start) {
        Map<Integer, Double> dist = new HashMap<>();
        if (!nodes.containsKey(start)) return dist;
        PriorityQueue<double[]> pq = new PriorityQueue<>(Comparator.comparingDouble(a -> a[1]));
        dist.put(start, 0.0);
        pq.add(new double[]{start, 0});
        while (!pq.isEmpty()) {
            double[] cur = pq.poll();
            int id = (int) cur[0];
            if (cur[1] > dist.getOrDefault(id, Double.MAX_VALUE)) continue;
            Node n = nodes.get(id);
            for (int o : n.links) {
                Node on = nodes.get(o);
                if (on == null) continue;
                double nd = cur[1] + n.dist(on);
                if (nd < dist.getOrDefault(o, Double.MAX_VALUE)) {
                    dist.put(o, nd);
                    pq.add(new double[]{o, nd});
                }
            }
        }
        return dist;
    }

    /**
     * The stretch of road around a node, up to (not including) the nearest
     * junctions; ends of the road are included. Used by "Remove Branch".
     */
    public Set<Integer> branch(int start) {
        Set<Integer> out = new HashSet<>();
        Node s = nodes.get(start);
        if (s == null) return out;
        if (s.links.size() >= 3) { out.add(start); return out; }
        Deque<Integer> q = new ArrayDeque<>();
        q.add(start);
        out.add(start);
        while (!q.isEmpty()) {
            Node n = nodes.get(q.poll());
            for (int o : n.links) {
                Node on = nodes.get(o);
                if (on == null || out.contains(o)) continue;
                if (on.links.size() >= 3) continue;   // stop at junctions
                out.add(o);
                q.add(o);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ signs

    public LinkedSign sign(String world, int x, int y, int z) {
        return signs.get(LinkedSign.key(world, x, y, z));
    }

    public Collection<LinkedSign> signs() { return signs.values(); }

    public void putSign(LinkedSign s) { signs.put(s.key(), s); dirty = true; }

    public LinkedSign removeSign(String world, int x, int y, int z) {
        LinkedSign s = signs.remove(LinkedSign.key(world, x, y, z));
        if (s != null) dirty = true;
        return s;
    }

    // ------------------------------------------------------------------ stats

    public Stats stats(UUID id) {
        return stats.computeIfAbsent(id.toString(), k -> new Stats());
    }

    public void markDirty() { dirty = true; }

    // ------------------------------------------------------------------ storage

    private static long chunkKey(int cx, int cz) { return ((long) cx << 32) ^ (cz & 0xffffffffL); }

    private void indexAdd(Node n) {
        index.computeIfAbsent(n.world, k -> new HashMap<>())
             .computeIfAbsent(chunkKey(n.x >> 4, n.z >> 4), k -> new ArrayList<>()).add(n.id);
    }

    private void indexRemove(Node n) {
        Map<Long, List<Integer>> w = index.get(n.world);
        if (w == null) return;
        List<Integer> l = w.get(chunkKey(n.x >> 4, n.z >> 4));
        if (l != null) l.remove(Integer.valueOf(n.id));
    }

    public void load() throws IOException {
        if (!file.exists()) return;
        try (Reader r = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            Saved s = gson.fromJson(r, Saved.class);
            if (s == null) return;
            nextId = s.nextId;
            for (Node n : s.nodes) {
                if (n.links == null) n.links = new HashSet<>();
                nextId = Math.max(nextId, n.id + 1);      // never hand out an id that's in use
                nodes.put(n.id, n);
                indexAdd(n);
            }
            for (LinkedSign sg : s.signs) if (nodes.containsKey(sg.node)) signs.put(sg.key(), sg);
            if (s.stats != null) stats.putAll(s.stats);
        }
    }

    public boolean isDirty() { return dirty; }

    /** The whole network as JSON, frozen at one moment so it can be written from another thread. */
    public record Snapshot(long number, String json) { }

    /** Call on the main thread. */
    public Snapshot snapshot() {
        Saved s = new Saved();
        s.nextId = nextId;
        s.nodes.addAll(nodes.values());
        s.signs.addAll(signs.values());
        s.stats.putAll(stats);
        dirty = false;
        return new Snapshot(++snapshots, gson.toJson(s));
    }

    /** Safe from any thread. An older snapshot never overwrites a newer one. */
    public synchronized void write(Snapshot snap) throws IOException {
        if (snap.number() <= written) return;
        File tmp = new File(file.getPath() + ".tmp");
        file.getParentFile().mkdirs();
        try (Writer w = Files.newBufferedWriter(tmp.toPath(), StandardCharsets.UTF_8)) {
            w.write(snap.json());
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        written = snap.number();
    }

    public void save() throws IOException {
        try {
            write(snapshot());
        } catch (IOException e) {
            dirty = true;
            throw e;
        }
    }

    public void clear() {
        nodes.clear(); signs.clear(); index.clear();
        dirty = true;
    }
}
