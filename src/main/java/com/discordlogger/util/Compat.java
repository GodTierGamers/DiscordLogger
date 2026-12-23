package com.discordlogger.util;

import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.List;

/**
 * Registers listeners whose event does not exist on every supported server.
 *
 * <h2>The problem this solves</h2>
 *
 * <p>The plugin supports servers from 1.8.8 up, and two events it listens to arrived
 * later: {@code PlayerAdvancementDoneEvent} in 1.12 (advancements did not exist at
 * all before then — 1.8 had achievements, a different event that 1.12 removed) and
 * {@code PlayerCommandSendEvent} in 1.13. A listener class naming a missing event
 * cannot even be loaded on an old server: registering it throws
 * {@link NoClassDefFoundError} out of {@code onEnable}, taking the whole plugin with
 * it.
 *
 * <h2>Why the reflection stops here</h2>
 *
 * <p>Only the <em>instantiation</em> goes through reflection. The listener classes
 * themselves are ordinary compiled code, built against the 1.13 API like everything
 * else, so their handler bodies keep full type checking and stay unit-testable —
 * {@code CommandVisibilityTest} covers exactly that logic today and continues to.
 *
 * <p>That is the whole reason this is a loader rather than a reflective listener.
 * Doing it the other way — probing the API inside each handler — would have put the
 * feature logic on a path no compiler and no test can reach, and advancement logging
 * is a feature every current server relies on. Silent breakage there reads as
 * "advancements stopped appearing", which nobody reports.
 *
 * <p>CI proves the rest of the plugin really is 1.8.8-clean: the {@code compat-floor}
 * job compiles against the floor with these two classes excluded, so any other file
 * reaching for a newer API fails there.
 */
public final class Compat {

    /**
     * The gated wiring, declared once.
     *
     * <p>These live here rather than inline at the call sites so that
     * {@code CompatTest} can assert the values actually in use. Inline literals would
     * let a rename update the call site and the test independently, which is the one
     * way this could still break silently.
     */
    public static final String ADVANCEMENT_EVENT =
            "org.bukkit.event.player.PlayerAdvancementDoneEvent";
    public static final String ADVANCEMENT_LISTENER =
            "com.discordlogger.listener.player.PlayerAdvancement";
    public static final String COMMAND_SEND_EVENT =
            "org.bukkit.event.player.PlayerCommandSendEvent";
    public static final String COMMAND_SEND_LISTENER =
            "com.discordlogger.command.CommandVisibility";
    public static final String BLOCK_EXPLODE_EVENT =
            "org.bukkit.event.block.BlockExplodeEvent";
    public static final String BLOCK_EXPLODE_LISTENER =
            "com.discordlogger.listener.server.BlockExplosion";
    /**
     * LuckPerms' API entry point.
     *
     * <p>Not a version gate like the rest -- it is a plugin that may simply not be
     * installed -- but it lands in exactly the same place: a log category that is
     * switched on and cannot fire. Declared here rather than beside the listener so
     * the gate string and the notice below cannot drift apart, which is the only way
     * this breaks quietly.
     */
    public static final String LUCKPERMS_PROVIDER =
            "net.luckperms.api.LuckPermsProvider";
    public static final String ACHIEVEMENT_EVENT =
            "org.bukkit.event.player.PlayerAchievementAwardedEvent";
    public static final String ACHIEVEMENT_LISTENER =
            "com.discordlogger.listener.player.PlayerAchievement";

    private Compat() {}

    /**
     * Log categories that are switched on but cannot fire on this server.
     *
     * <p>The gates above make an old server work; they do not make it explain itself.
     * An admin who enables a category and sees nothing has no way to tell a broken
     * plugin from a version that never had the feature, and the config comment only
     * helps someone who thinks to reread the file. This is what {@code /discordlogger
     * doctor} reports and what startup logs, so the answer is in both places someone
     * would look.
     *
     * <p>Deliberately narrow. A gate is only a hole when nothing else covers the same
     * setting: advancements and achievements share one switch and between them span
     * 1.8 upward, so neither is ever reported, and the tab-completion gate has no
     * setting to contradict. Two cases survive that test today -- block explosions,
     * which need 1.8.3, and permission logging, which needs LuckPerms. The second is
     * a missing plugin rather than an old server, but it lands in the same place: a
     * category switched on that cannot fire, with nothing else to explain it.
     */
    public static List<String> unavailableFeatures(JavaPlugin plugin) {
        final List<String> out = new ArrayList<>();
        if (plugin == null) return out;

        if (plugin.getConfig().getBoolean("log.server.explosion.enabled", false)
                && !hasClass(BLOCK_EXPLODE_EVENT)) {
            out.add("Block explosions (beds, respawn anchors) need Minecraft 1.8.3, so they "
                    + "are not logged here. Explosions with an entity behind them -- creepers, "
                    + "TNT -- still are.");
        }

        // Unreachable on any released server, because the two events between them cover
        // 1.8 upward. Kept so the method means "every enabled category this server cannot
        // deliver" rather than "the one case that happened to exist when it was written".
        if (plugin.getConfig().getBoolean("log.player.advancement.enabled", true)
                && !hasClass(ADVANCEMENT_EVENT) && !hasClass(ACHIEVEMENT_EVENT)) {
            out.add("Neither advancements nor achievements are available on this server, so "
                    + "log.player.advancement has nothing to report.");
        }

        if (plugin.getConfig().getBoolean("log.moderation.permission.enabled", true)
                && !hasClass(LUCKPERMS_PROVIDER)) {
            out.add("Permission logging needs LuckPerms, which is not installed here, so "
                    + "log.moderation.permission has nothing to report. Bukkit op changes "
                    + "are logged separately and are unaffected.");
        }
        return out;
    }

    /** Whether this server provides {@code className}. */
    public static boolean hasClass(String className) {
        try {
            Class.forName(className);
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    /**
     * Builds {@code listenerClass} if {@code requiredEventClass} exists here.
     *
     * @return the listener, or {@code null} when the server is too old for it — the
     *         caller skips registration and the feature is simply absent, which is
     *         the honest outcome for an event the server will never fire.
     */
    public static Listener listenerIfPresent(String requiredEventClass,
                                             String listenerClass,
                                             Class<?>[] signature,
                                             Object... args) {
        if (!hasClass(requiredEventClass)) return null;
        try {
            final Class<?> type = Class.forName(listenerClass);
            final Constructor<?> ctor = type.getConstructor(signature);
            return (Listener) ctor.newInstance(args);
        } catch (Exception | LinkageError e) {
            // The event exists but the listener would not load. Never worth taking
            // the plugin down over one optional log category.
            return null;
        }
    }

    /** Convenience for the common {@code (JavaPlugin)} constructor. */
    public static Listener listenerIfPresent(String requiredEventClass,
                                             String listenerClass,
                                             JavaPlugin plugin) {
        return listenerIfPresent(requiredEventClass, listenerClass,
                new Class<?>[] { JavaPlugin.class }, plugin);
    }
}
