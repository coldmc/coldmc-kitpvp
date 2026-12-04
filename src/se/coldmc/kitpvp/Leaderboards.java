package se.coldmc.kitpvp;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Ranked leaderboards (ELO, Best Killstreaks, Active Streaks, Wins, Duel Wins, K/D)
 * plus floating TextDisplay boards placed in the arena world (leaderboards.yml).
 */
public final class Leaderboards implements Listener {
    public record Entry(PlayerData data, int rank, double value) {}

    public static final class DisplayBoard {
        public final String id;
        public String board;       // elo, best_streak, streak, kills, duel_wins, kd
        public String location;    // "world, x, y, z, yaw, pitch"
        public int lines = 10;
        public float scale = 1.1f;
        public String billboard = "VERTICAL";
        public UUID entityId;

        public DisplayBoard(String id, String board, String location) {
            this.id = id;
            this.board = board;
            this.location = location;
        }
    }

    /** The standard boards shown in the GUI, commands, and floating displays. */
    public static final List<String> BOARDS = List.of("elo", "best_streak", "streak", "kills", "duel_wins", "kd");

    private final KitPvP plugin;
    private final NamespacedKey tagKey;
    public final Map<String, DisplayBoard> displays = new LinkedHashMap<>();
    private boolean dirty = true;
    private int tickCounter = 0;

    public Leaderboards(KitPvP plugin) {
        this.plugin = plugin;
        this.tagKey = new NamespacedKey(plugin, "leaderboard_id");
    }

    public static String normalizeBoard(String raw) {
        if (raw == null || raw.isEmpty()) return "elo";
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "elo", "ranked", "rank", "rating", "top" -> "elo";
            case "best_streak", "beststreak", "streaks", "killstreaks", "killstreak", "ks", "max_streak" -> "best_streak";
            case "streak", "active_streak", "active_streaks", "active", "current_streak", "live_streak" -> "streak";
            case "kills", "wins" -> "kills";
            case "duel_wins", "duels", "duel" -> "duel_wins";
            case "kd", "kdr" -> "kd";
            default -> raw.toLowerCase(Locale.ROOT);
        };
    }

    public double valueOf(PlayerData d, String board, String kit) {
        if (d == null) return 0;
        String b = normalizeBoard(board);
        if (b.equals("elo")) return plugin.ranked.elo(d);
        if (b.equals("coins")) return plugin.game.balance(d);
        if (b.equals("kd")) return d.kd();
        return kit == null ? d.stat(b) : d.kitStat(kit, b);
    }

    /** Ranked entries for a board (highest first, bots excluded). */
    public List<Entry> entries(String board, String kit, int limit) {
        String b = normalizeBoard(board);
        List<PlayerData> pool = new ArrayList<>();
        for (PlayerData d : plugin.game.data.values()) {
            if (d.bot) continue;
            if (b.equals("elo")) {
                if (!plugin.ranked.qualified(d)) continue;
            } else {
                double v = valueOf(d, b, kit);
                if (v <= 0) continue;
            }
            pool.add(d);
        }
        Comparator<PlayerData> cmp = Comparator.comparingDouble((PlayerData d) -> valueOf(d, b, kit))
                .thenComparingDouble(d -> d.stat("kills"))
                .reversed()
                .thenComparing(d -> d.name, String.CASE_INSENSITIVE_ORDER);
        pool.sort(cmp);
        int max = limit <= 0 ? pool.size() : Math.min(limit, pool.size());
        List<Entry> out = new ArrayList<>(max);
        for (int i = 0; i < max; i++) {
            PlayerData d = pool.get(i);
            out.add(new Entry(d, i + 1, valueOf(d, b, kit)));
        }
        return out;
    }

    /** 1-based rank of a player on a board, or 0 if not on the board. */
    public int rankOf(UUID uuid, String board) {
        List<Entry> all = entries(board, null, 0);
        for (Entry e : all) if (e.data.uuid.equals(uuid)) return e.rank;
        return 0;
    }

    public String boardTitle(String board) {
        String b = normalizeBoard(board);
        String key = "Leaderboards.Boards." + b + ".Name";
        return plugin.lang.has(key) ? plugin.lang.raw(key) : plugin.game.statName(b);
    }

    /** True when this leaderboard entry represents a currently active (live) killstreak. */
    public boolean isActiveStreak(PlayerData d, String board, double value) {
        if (d == null) return false;
        String b = normalizeBoard(board);
        double cur = d.stat("streak");
        if (cur <= 0) return false;
        if (b.equals("streak")) return true;
        if (b.equals("best_streak")) return cur >= value - 0.001;
        return false;
    }

    public String formatValue(PlayerData d, String board, double value) {
        String b = normalizeBoard(board);
        if (b.equals("elo")) {
            Ranked.Tier t = plugin.ranked.tierOf(value);
            return plugin.lang.raw("Leaderboards.Value-Elo", "value", Game.num(value), "tier", t.label());
        }
        if (isActiveStreak(d, b, value)) {
            return plugin.lang.raw("Leaderboards.Value-Active-Streak", "value", Game.num(value));
        }
        return plugin.lang.raw("Leaderboards.Value", "value", Game.num(value));
    }

    public void markDirty() { dirty = true; }

    // ================================================================ floating TextDisplay boards

    private File file() { return new File(plugin.getDataFolder(), "leaderboards.yml"); }

    public void load() {
        removeAllEntities();
        displays.clear();
        File f = file();
        if (!f.exists() && plugin.getResource("leaderboards.yml") != null) {
            plugin.saveResource("leaderboards.yml", false);
        }
        if (!f.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(f);
        ConfigurationSection s = y.getConfigurationSection("Leaderboards");
        if (s != null) for (String id : s.getKeys(false)) {
            ConfigurationSection one = s.getConfigurationSection(id);
            if (one == null) continue;
            DisplayBoard db = new DisplayBoard(id, normalizeBoard(one.getString("Board", "elo")), one.getString("Location", ""));
            db.lines = Math.max(1, Math.min(20, one.getInt("Lines", 10)));
            db.scale = (float) Math.max(0.4, Math.min(4.0, one.getDouble("Scale", 1.1)));
            db.billboard = one.getString("Billboard", "VERTICAL").toUpperCase(Locale.ROOT);
            displays.put(id.toLowerCase(Locale.ROOT), db);
        }
        dirty = true;
        refreshAll();
    }

    public void save() {
        YamlConfiguration y = new YamlConfiguration();
        y.options().setHeader(List.of(
                "Floating in-world KitPvP leaderboards (TextDisplay entities).",
                "Boards: elo, best_streak, streak, kills, duel_wins, kd.",
                "Managed in game with /kp admin leaderboard set|remove|list|refresh|tp."
        ));
        for (DisplayBoard db : displays.values()) {
            String p = "Leaderboards." + db.id + ".";
            y.set(p + "Board", db.board);
            y.set(p + "Location", db.location);
            y.set(p + "Lines", db.lines);
            y.set(p + "Scale", Math.round(db.scale * 100.0) / 100.0);
            y.set(p + "Billboard", db.billboard);
        }
        try { y.save(file()); } catch (Exception e) { plugin.getLogger().warning("leaderboards.yml: " + e); }
    }

    public DisplayBoard setDisplay(String id, String board, Location loc, int lines) {
        String key = id.toLowerCase(Locale.ROOT);
        DisplayBoard existing = displays.get(key);
        if (existing != null) despawn(existing);
        DisplayBoard db = new DisplayBoard(id, normalizeBoard(board), Arena.toText(loc));
        db.lines = Math.max(1, Math.min(20, lines));
        displays.put(key, db);
        save();
        dirty = true;
        updateDisplay(db);
        return db;
    }

    public boolean removeDisplay(String id) {
        DisplayBoard db = displays.remove(id.toLowerCase(Locale.ROOT));
        if (db == null) return false;
        despawn(db);
        save();
        return true;
    }

    public DisplayBoard display(String id) {
        return id == null ? null : displays.get(id.toLowerCase(Locale.ROOT));
    }

    /** Called once per second by Game.tick(). Refreshes floating displays when dirty or on interval. */
    public void tick() {
        if (displays.isEmpty()) return;
        int interval = Math.max(5, plugin.getConfig().getInt("Leaderboards.Refresh-Seconds", 15));
        tickCounter++;
        if (dirty || tickCounter >= interval) {
            tickCounter = 0;
            dirty = false;
            refreshAll();
        }
    }

    public void refreshAll() {
        for (DisplayBoard db : displays.values()) updateDisplay(db);
    }

    private void updateDisplay(DisplayBoard db) {
        Location loc = Arena.toLocation(db.location);
        if (loc == null || loc.getWorld() == null) return;
        World w = loc.getWorld();
        if (!w.isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4)) return;

        TextDisplay td = findEntity(db);
        if (td == null || td.isDead() || !td.isValid()) {
            // Clean any stray entity with the same id in this chunk before spawning
            for (Entity en : w.getNearbyEntities(loc, 3, 3, 3)) {
                if (en instanceof TextDisplay old && db.id.equalsIgnoreCase(old.getPersistentDataContainer().get(tagKey, PersistentDataType.STRING))) {
                    old.remove();
                }
            }
            td = w.spawn(loc, TextDisplay.class, e -> {
                e.setPersistent(false);
                e.setShadowed(true);
                e.setSeeThrough(false);
                e.setAlignment(TextDisplay.TextAlignment.CENTER);
                e.setLineWidth(260);
                e.setBackgroundColor(Color.fromARGB(165, 14, 14, 24));
                try { e.setBillboard(Display.Billboard.valueOf(db.billboard)); }
                catch (IllegalArgumentException ex) { e.setBillboard(Display.Billboard.VERTICAL); }
                e.setTransformation(new Transformation(
                        new Vector3f(0, 0, 0),
                        new AxisAngle4f(0, 0, 0, 1),
                        new Vector3f(db.scale, db.scale, db.scale),
                        new AxisAngle4f(0, 0, 0, 1)
                ));
                e.getPersistentDataContainer().set(tagKey, PersistentDataType.STRING, db.id);
            });
            db.entityId = td.getUniqueId();
        } else if (td.getLocation().distanceSquared(loc) > 0.04) {
            td.teleport(loc);
        }
        td.text(renderBoardText(db));
    }

    private Component renderBoardText(DisplayBoard db) {
        List<String> lines = new ArrayList<>();
        lines.add(plugin.lang.raw("Leaderboards.Display.Header", "board", boardTitle(db.board)));
        List<Entry> top = entries(db.board, null, db.lines);
        if (top.isEmpty()) {
            lines.add(plugin.lang.raw("Leaderboards.Display.Empty"));
        } else {
            for (Entry e : top) {
                String medal = switch (e.rank) {
                    case 1 -> "&6&l#1";
                    case 2 -> "&f&l#2";
                    case 3 -> "&#cd7f32&l#3";
                    default -> "&7#" + e.rank;
                };
                String val = formatValue(e.data, db.board, e.value);
                String lineKey = isActiveStreak(e.data, db.board, e.value)
                        ? "Leaderboards.Display.Line-Active-Streak"
                        : "Leaderboards.Display.Line";
                lines.add(plugin.lang.raw(lineKey,
                        "medal", medal, "rank", e.rank, "player", e.data.name, "value", val));
            }
        }
        String footer = plugin.lang.raw("Leaderboards.Display.Footer");
        if (!footer.isEmpty()) lines.add(footer);
        return Lang.color(String.join("\n", lines));
    }

    private TextDisplay findEntity(DisplayBoard db) {
        if (db.entityId == null) return null;
        Entity e = Bukkit.getEntity(db.entityId);
        return e instanceof TextDisplay td ? td : null;
    }

    private void despawn(DisplayBoard db) {
        TextDisplay td = findEntity(db);
        if (td != null) td.remove();
        db.entityId = null;
    }

    public void removeAllEntities() {
        for (DisplayBoard db : displays.values()) despawn(db);
        for (World w : Bukkit.getWorlds()) {
            for (TextDisplay td : w.getEntitiesByClass(TextDisplay.class)) {
                if (td.getPersistentDataContainer().has(tagKey, PersistentDataType.STRING)) td.remove();
            }
        }
    }

    @EventHandler
    public void onChunkLoad(ChunkLoadEvent e) {
        if (displays.isEmpty()) return;
        String wn = e.getWorld().getName();
        int cx = e.getChunk().getX(), cz = e.getChunk().getZ();
        for (DisplayBoard db : displays.values()) {
            Location loc = Arena.toLocation(db.location);
            if (loc != null && loc.getWorld() != null && loc.getWorld().getName().equals(wn)
                    && (loc.getBlockX() >> 4) == cx && (loc.getBlockZ() >> 4) == cz) {
                Bukkit.getScheduler().runTask(plugin, () -> updateDisplay(db));
            }
        }
    }
}
