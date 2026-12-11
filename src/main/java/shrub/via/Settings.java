package shrub.via;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.configuration.file.FileConfiguration;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** config.yml, read once on start and on /via reload. */
public final class Settings {
    public int checkRadius;
    public double qualityThreshold;
    public int nodeMin, nodeMax;
    public int utilityDistance;
    public int signLinkDistance;
    public Set<String> pathIds = new HashSet<>();
    public List<String> pathStrings;
    private final List<Tag<Material>> pathTags = new ArrayList<>();
    public Set<String> invalidWorlds = new HashSet<>();
    public int fatigueSeconds;
    public double speedBoost;
    public boolean directWarp;
    public boolean protectRoads;
    public boolean remoteMap;
    public boolean teleportParticles;
    public boolean signParticles;
    public boolean allowSelftest;
    public String guideUrl;

    public static Settings from(FileConfiguration c) {
        Settings s = new Settings();
        s.checkRadius = Math.max(1, c.getInt("charting.infrastructure-check-radius", 2));
        s.qualityThreshold = clamp(c.getDouble("charting.path-quality-threshold", 0.3), 0, 1);
        s.nodeMin = Math.max(1, c.getInt("charting.node-distance-minimum", 4));
        s.nodeMax = Math.max(s.nodeMin + 1, c.getInt("charting.node-distance-maximum", 8));
        s.utilityDistance = Math.max(1, c.getInt("charting.node-utility-distance", 3));
        s.signLinkDistance = Math.max(1, c.getInt("charting.sign-link-distance", 4));
        for (String id : c.getStringList("charting.path-block-ids")) s.pathIds.add(id.toLowerCase(Locale.ROOT).replace("minecraft:", ""));
        for (String t : c.getStringList("charting.path-block-tags")) {
            NamespacedKey key = NamespacedKey.fromString(t.toLowerCase(Locale.ROOT));
            Tag<Material> tag = key == null ? null : Bukkit.getTag(Tag.REGISTRY_BLOCKS, key, Material.class);
            if (tag != null) s.pathTags.add(tag);
            else Bukkit.getLogger().warning("[ViaIndignata] path-block-tags: there's no block tag called \"" + t + "\"");
        }
        s.pathStrings = c.getStringList("charting.path-block-substrings");
        for (String w : c.getStringList("charting.disabled-worlds")) s.invalidWorlds.add(w);
        s.protectRoads = c.getBoolean("charting.protect-roads", true);
        s.fatigueSeconds = Math.max(0, c.getInt("warp.travel-fatigue-seconds", 6));
        s.speedBoost = clamp(c.getDouble("warp.road-speed-boost", 0.4), 0, 5);
        s.directWarp = c.getBoolean("warp.direct-warp", false);
        s.remoteMap = c.getBoolean("warp.remote-map-access", true);
        s.teleportParticles = c.getBoolean("visuals.teleport-particles", true);
        s.signParticles = c.getBoolean("visuals.linked-sign-particles", true);
        s.allowSelftest = c.getBoolean("admin.allow-selftest", false);
        s.guideUrl = c.getString("guide-url", "https://tann2019.github.io/via-indignata/");
        return s;
    }

    private static double clamp(double v, double lo, double hi) { return Math.max(lo, Math.min(hi, v)); }

    /** Is this a built ("infrastructure") block rather than natural ground? */
    public boolean isInfrastructure(Material m) {
        if (m.isAir()) return false;
        String key = m.getKey().getKey();
        if (pathIds.contains(key)) return true;
        for (Tag<Material> t : pathTags) if (t.isTagged(m)) return true;
        for (String s : pathStrings) if (key.contains(s)) return true;
        return false;
    }

    /** Fraction of the (2r+1)x(2r+1) area under the player that is road. */
    public double quality(Location at) {
        World w = at.getWorld();
        int bx = at.getBlockX(), by = at.getBlockY(), bz = at.getBlockZ();
        int good = 0, total = 0;
        for (int dx = -checkRadius; dx <= checkRadius; dx++) {
            for (int dz = -checkRadius; dz <= checkRadius; dz++) {
                total++;
                Block feet = w.getBlockAt(bx + dx, by, bz + dz);
                // Slabs, carpets, paths and rails sit at foot level; otherwise look at the ground.
                Material m = feet.getType();
                if (m.isAir() || !feet.isSolid() && !isInfrastructure(m)) m = w.getBlockAt(bx + dx, by - 1, bz + dz).getType();
                if (isInfrastructure(m)) good++;
            }
        }
        return total == 0 ? 0 : (double) good / total;
    }

    public int areaSize() { return (2 * checkRadius + 1) * (2 * checkRadius + 1); }
}
