package se.coldmc.kitpvp;

import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.metadata.MetadataValue;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** Ranked ELO rating and tier ladder for KitPvP (both FFA kills and Duels). */
public final class Ranked {
    public record Tier(String name, String color, double minElo) {
        public String label() { return color + name; }
    }

    private final KitPvP plugin;
    private boolean enabled = true;
    private double startingElo = 1000;
    private double minElo = 0;
    private double kFactorFfa = 20;
    private double kFactorDuel = 32;
    private int minChange = 1;
    private double upsetBonusPer100 = 0.25;
    private double upsetMaxMultiplier = 3.0;
    private double botElo = 1000;
    private int minGamesForBoard = 1;
    private final List<Tier> tiers = new ArrayList<>();

    public Ranked(KitPvP plugin) { this.plugin = plugin; }

    public void load() {
        ConfigurationSection c = plugin.getConfig().getConfigurationSection("Ranked");
        tiers.clear();
        if (c == null) {
            enabled = true;
            startingElo = 1000;
            minElo = 0;
            kFactorFfa = 20;
            kFactorDuel = 32;
            minChange = 1;
            upsetBonusPer100 = 0.25;
            upsetMaxMultiplier = 3.0;
            botElo = 1000;
            minGamesForBoard = 1;
            loadDefaults();
            return;
        }
        enabled = c.getBoolean("Enabled", true);
        startingElo = c.getDouble("Starting-Elo", 1000);
        minElo = c.getDouble("Min-Elo", 0);
        kFactorFfa = c.getDouble("K-Factor-FFA", 20);
        kFactorDuel = c.getDouble("K-Factor-Duel", 32);
        minChange = Math.max(0, c.getInt("Min-Change", 1));
        upsetBonusPer100 = Math.max(0, c.getDouble("Upset-Bonus-Per-100", 0.25));
        upsetMaxMultiplier = Math.max(1.0, c.getDouble("Upset-Max-Multiplier", 3.0));
        botElo = c.getDouble("Bot-Elo", 1000);
        minGamesForBoard = Math.max(0, c.getInt("Min-Games-For-Board", 1));
        for (String line : c.getStringList("Tiers")) {
            // Format: "Name:color:minElo" e.g. "Diamond:&#00a9ff:1600"
            int first = line.indexOf(':');
            int last = line.lastIndexOf(':');
            if (first <= 0 || last <= first) continue;
            String name = line.substring(0, first).trim();
            String color = line.substring(first + 1, last).trim();
            try {
                double req = Double.parseDouble(line.substring(last + 1).trim());
                tiers.add(new Tier(name, color, req));
            } catch (NumberFormatException ignored) {}
        }
        if (tiers.isEmpty()) loadDefaults();
        tiers.sort(Comparator.comparingDouble(Tier::minElo));
    }

    private void loadDefaults() {
        tiers.add(new Tier("Bronze", "&#cd7f32", 0));
        tiers.add(new Tier("Silver", "&7", 1100));
        tiers.add(new Tier("Gold", "&e", 1250));
        tiers.add(new Tier("Platinum", "&b", 1400));
        tiers.add(new Tier("Diamond", "&#00a9ff", 1600));
        tiers.add(new Tier("Master", "&#aa60ff", 1850));
        tiers.add(new Tier("Grandmaster", "&#ff4f63", 2100));
    }

    public boolean enabled() { return enabled; }
    public double startingElo() { return startingElo; }
    public double minElo() { return minElo; }
    public List<Tier> tiers() { return tiers; }

    /** Current rating of a player. Bots read their ColdPlayersPlus profile ELO (cpp_bot_elo) with Bot-Elo fallback. */
    public double elo(PlayerData d) {
        if (d == null) return startingElo;
        if (d.bot) {
            Player p = Bukkit.getPlayer(d.uuid);
            if (p != null && p.hasMetadata("cpp_bot_elo")) {
                for (MetadataValue mv : p.getMetadata("cpp_bot_elo")) {
                    double v = mv.asDouble();
                    if (Double.isFinite(v) && v >= 0) return v;
                }
            }
            return botElo;
        }
        return d.hasElo ? d.elo : startingElo;
    }

    public double peakElo(PlayerData d) {
        if (d == null) return startingElo;
        return Math.max(elo(d), d.stat("peak_elo"));
    }

    /** True if the player qualifies to appear on the Ranked ELO leaderboard. */
    public boolean qualified(PlayerData d) {
        if (d == null || d.bot) return false;
        if (minGamesForBoard <= 0) return true;
        double games = d.stat("kills") + d.stat("deaths") + d.stat("duel_wins") + d.stat("duel_losses");
        return games >= minGamesForBoard || (d.hasElo && Math.abs(d.elo - startingElo) >= 0.01);
    }

    public Tier tierOf(double elo) {
        Tier best = tiers.get(0);
        for (Tier t : tiers) if (elo >= t.minElo) best = t;
        return best;
    }

    public Tier tierOf(PlayerData d) { return tierOf(elo(d)); }

    public Tier nextTier(double elo) {
        for (Tier t : tiers) if (t.minElo > elo) return t;
        return null;
    }

    public void setElo(PlayerData d, double value) {
        if (d == null || d.bot) return;
        double clamped = Math.max(minElo, Math.round(value));
        d.elo = clamped;
        d.hasElo = true;
        if (clamped > d.stat("peak_elo")) d.set("peak_elo", clamped, null);
        d.dirty = true;
        if (plugin.leaderboards != null) plugin.leaderboards.markDirty();
    }

    /**
     * Applies Elo rating changes for a fight between winner and loser.
     * Both FFA kills (duel = false) and Duels (duel = true) call this once per outcome.
     */
    public void recordMatch(Session winner, Session loser, boolean duel) {
        if (!enabled || winner == null || loser == null || winner == loser) return;
        double k = duel ? kFactorDuel : kFactorFfa;
        if (k <= 0) return;

        PlayerData wd = winner.data;
        PlayerData ld = loser.data;
        double wOld = elo(wd);
        double lOld = elo(ld);

        double expectedWin = 1.0 / (1.0 + Math.pow(10.0, (lOld - wOld) / 400.0));
        int baseDelta = Math.max(minChange, (int) Math.round(k * (1.0 - expectedWin)));
        double upsetMult = 1.0;
        if (lOld > wOld && upsetBonusPer100 > 0 && upsetMaxMultiplier > 1.0) {
            upsetMult = Math.min(upsetMaxMultiplier, 1.0 + ((lOld - wOld) / 100.0) * upsetBonusPer100);
        }
        int winDelta = Math.max(minChange, (int) Math.round(baseDelta * upsetMult));

        if (!wd.bot) {
            Tier before = tierOf(wOld);
            double wNew = Math.max(minElo, Math.round(wOld + winDelta));
            wd.elo = wNew;
            wd.hasElo = true;
            if (wNew > wd.stat("peak_elo")) wd.set("peak_elo", wNew, null);
            wd.dirty = true;
            Tier after = tierOf(wNew);
            plugin.lang.send(winner.player, "Ranked.Gain",
                    "change", winDelta, "elo", Game.num(wNew), "tier", after.label(), "opponent", loser.player.getName());
            if (!after.name().equals(before.name()) && after.minElo() > before.minElo()) {
                plugin.lang.send(winner.player, "Ranked.Promoted", "tier", after.label(), "elo", Game.num(wNew));
                winner.player.playSound(winner.player.getLocation(), "entity.player.levelup", 1f, 1.2f);
            }
        }

        if (!ld.bot) {
            Tier before = tierOf(lOld);
            double lNew = Math.max(minElo, Math.round(lOld - baseDelta));
            int actualLoss = (int) Math.round(lOld - lNew);
            ld.elo = lNew;
            ld.hasElo = true;
            if (ld.stat("peak_elo") <= 0) ld.set("peak_elo", Math.max(lOld, lNew), null);
            ld.dirty = true;
            Tier after = tierOf(lNew);
            if (actualLoss > 0) {
                plugin.lang.send(loser.player, "Ranked.Loss",
                        "change", actualLoss, "elo", Game.num(lNew), "tier", after.label(), "opponent", winner.player.getName());
            }
            if (!after.name().equals(before.name()) && after.minElo() < before.minElo()) {
                plugin.lang.send(loser.player, "Ranked.Demoted", "tier", after.label(), "elo", Game.num(lNew));
            }
        }

        if (plugin.leaderboards != null) plugin.leaderboards.markDirty();
    }

    /** Formats a player's rank & ELO for display, e.g. "Gold (1280)". */
    public String formatRank(PlayerData d) {
        double e = elo(d);
        Tier t = tierOf(e);
        return plugin.lang.raw("Ranked.Format", "tier", t.label(), "elo", Game.num(e));
    }
}
