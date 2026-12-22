package com.discordlogger.listener.moderation;

import com.discordlogger.log.Log;
import com.discordlogger.util.Compat;
import com.discordlogger.util.Strings;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Logs rank and permission changes by reading LuckPerms' own action log.
 *
 * <h2>Why this is not a command sniffer</h2>
 *
 * <p>Every other moderation listener here watches {@code PlayerCommandPreprocessEvent}
 * and parses the command, because Bukkit bans and ops have no event of their own. That
 * approach is wrong for permissions, and not by a small margin: the LuckPerms web
 * editor is how most admins actually edit ranks, and it never runs a command on the
 * server at all. Neither does the API, and neither does a change made on another
 * server in a network with a shared database. A sniffer would quietly miss all three
 * and look like it worked, because {@code /lp user … parent add …} would still appear.
 *
 * <p>The config has long suggested a custom rule matching {@code lp user} for this. It
 * has exactly those gaps, and it cannot name what actually changed -- only what was
 * typed. This replaces it for anyone on LuckPerms.
 *
 * <h2>What is being read</h2>
 *
 * <p>{@code LogPublishEvent} carries an {@code Action}: who did it, who it was done to,
 * and LuckPerms' own one-line description of the change. That is already an audit
 * record, written for every mutation whatever its origin, so there is nothing to
 * reconstruct and nothing to guess.
 *
 * <p>Node events ({@code NodeAddEvent} and friends) were the other candidate and are
 * worse here for one decisive reason: they carry no actor. A permission log that
 * cannot say who made the change answers the least interesting half of the question.
 *
 * <h2>Why reflection, with no compile dependency</h2>
 *
 * <p>The same reasoning as {@link com.discordlogger.util.Placeholders} and
 * {@link com.discordlogger.util.ClientPlatform}: LuckPerms is on roughly seven in ten
 * servers, and the rest should not carry a compile-time coupling to a plugin they do
 * not run. Unlike {@link com.discordlogger.util.Compat}, the gate cannot stop at
 * construction -- there is no compiled-against API to hand a listener body, so the
 * whole interaction is reflective and every lookup is resolved once in
 * {@link #subscribe()} rather than per event.
 *
 * <p>Nothing here may throw into LuckPerms' dispatch. A reflective mismatch must cost
 * one log line, never somebody's permission change.
 */
public final class PermissionChanges {

    /**
     * The API surface, declared once.
     *
     * <p>Named constants rather than inline literals for the reason {@code Compat}
     * gives: a test can then assert the strings actually in use, so a typo fails the
     * build instead of silently subscribing to nothing.
     */
    public static final String EVENT_BUS_CLASS = "net.luckperms.api.event.EventBus";
    public static final String LOG_EVENT_CLASS = "net.luckperms.api.event.log.LogPublishEvent";
    public static final String ACTION_CLASS = "net.luckperms.api.actionlog.Action";
    public static final String SOURCE_CLASS = "net.luckperms.api.actionlog.Action$Source";
    public static final String TARGET_CLASS = "net.luckperms.api.actionlog.Action$Target";

    /** The config key this whole class exists to serve. */
    public static final String CONFIG_KEY = "log.moderation.permission.enabled";

    private final JavaPlugin plugin;

    /** LuckPerms' {@code EventSubscription}, kept only so it can be closed. */
    private volatile Object subscription;

    // Resolved once in subscribe(). Reflection per event would be the same lookups
    // repeated to reach a fixed answer, on a path that can fire in bursts.
    private Method getEntry;
    private Method getSource;
    private Method getTarget;
    private Method getDescription;
    private Method sourceName;
    private Method targetName;
    private Method targetType;
    private Method targetUniqueId;

    public PermissionChanges(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    /**
     * Whether LuckPerms is present.
     *
     * <p>The class name lives on {@link Compat} beside the notice that reports its
     * absence, so the two cannot disagree.
     */
    public static boolean available() {
        return Compat.hasClass(Compat.LUCKPERMS_PROVIDER);
    }

    /**
     * Subscribes to LuckPerms' action log.
     *
     * <p>Registered unconditionally, like every Bukkit listener here -- the enabled
     * check happens per event, which is what lets {@code /discordlogger reload} take
     * effect without re-registering anything.
     *
     * @return true when the subscription is live
     */
    public boolean subscribe() {
        if (!available()) return false;
        try {
            final Class<?> actionApi = Class.forName(ACTION_CLASS);
            final Class<?> sourceApi = Class.forName(SOURCE_CLASS);
            final Class<?> targetApi = Class.forName(TARGET_CLASS);

            this.getEntry = Class.forName(LOG_EVENT_CLASS).getMethod("getEntry");
            this.getSource = actionApi.getMethod("getSource");
            this.getTarget = actionApi.getMethod("getTarget");
            this.getDescription = actionApi.getMethod("getDescription");
            this.sourceName = sourceApi.getMethod("getName");
            this.targetName = targetApi.getMethod("getName");
            this.targetType = targetApi.getMethod("getType");
            this.targetUniqueId = targetApi.getMethod("getUniqueId");

            final Object api = Class.forName(Compat.LUCKPERMS_PROVIDER).getMethod("get").invoke(null);
            final Object bus = api.getClass().getMethod("getEventBus").invoke(api);

            final Consumer<Object> handler = this::handle;
            // The plugin-bound overload, so LuckPerms drops the subscription itself if
            // DiscordLogger is disabled without unsubscribe() running.
            final Method subscribe = Class.forName(EVENT_BUS_CLASS)
                    .getMethod("subscribe", Object.class, Class.class, Consumer.class);
            this.subscription = subscribe.invoke(
                    bus, plugin, Class.forName(LOG_EVENT_CLASS), handler);
            return this.subscription != null;
        } catch (Throwable apiMovedOrAbsent) {
            // LuckPerms is installed but not the shape expected -- an old build, or a
            // future one that renamed something. One log category is not worth a
            // startup failure, and the console says so rather than leaving it unsaid.
            plugin.getLogger().warning("LuckPerms is installed but its action log could "
                    + "not be read, so permission changes will not be logged. "
                    + "(" + apiMovedOrAbsent.getClass().getSimpleName() + ")");
            return false;
        }
    }

    /** Drops the subscription. Safe to call when there never was one. */
    public void unsubscribe() {
        final Object sub = this.subscription;
        this.subscription = null;
        if (sub == null) return;
        try {
            sub.getClass().getMethod("close").invoke(sub);
        } catch (Throwable alreadyGone) {
            // LuckPerms unregisters a plugin's handlers on disable anyway.
        }
    }

    /**
     * Posts one action.
     *
     * <p>Fires on whichever thread made the change, which may not be the main one --
     * {@code Log} is built for that, and nothing here touches the Bukkit API.
     */
    void handle(Object event) {
        try {
            // Spelled out rather than via CONFIG_KEY so the generator validator, which
            // pairs a literal key with its fallback, can check this one too.
            if (!plugin.getConfig().getBoolean("log.moderation.permission.enabled", true)) return;

            final Object action = getEntry.invoke(event);
            if (action == null) return;

            final Object source = getSource.invoke(action);
            final Object target = getTarget.invoke(action);

            final String actor = text(source == null ? null : sourceName.invoke(source));
            final String subject = text(target == null ? null : targetName.invoke(target));
            final String kind = target == null ? "" : text(targetType.invoke(target));
            final String change = text(getDescription.invoke(action));

            final List<Log.Field> fields = new ArrayList<>();
            fields.add(new Log.Field(subjectLabel(kind), Log.mdEscape(subject)));
            fields.add(new Log.Field("Change:", Log.mdEscape(change)));
            fields.add(new Log.Field("Changed by:", Log.mdEscape(actor)));

            Log.eventFieldsWithThumb(
                    "permission",                  // log.moderation.permission.color
                    title(kind),
                    null,                          // author -> embeds.author
                    fields,
                    thumbFor(kind, target));
        } catch (Throwable neverIntoLuckPerms) {
            // Deliberately swallowed. This runs inside LuckPerms' own dispatch, and a
            // logging plugin must not be able to break a permission change.
        }
    }

    /** LuckPerms reports USER, GROUP or TRACK; anything else is read as a user. */
    private static String subjectLabel(String kind) {
        if ("GROUP".equals(kind)) return "Group:";
        if ("TRACK".equals(kind)) return "Track:";
        return "Player Name:";
    }

    /** Named for what changed, so the embed reads correctly without the fields. */
    static String title(String kind) {
        if ("GROUP".equals(kind)) return "Group Permissions Changed";
        if ("TRACK".equals(kind)) return "Track Changed";
        return "Player Permissions Changed";
    }

    /** A head, but only for a real player -- a group has no face. */
    private String thumbFor(String kind, Object target) throws Exception {
        if (target == null || "GROUP".equals(kind) || "TRACK".equals(kind)) return null;
        final Object maybe = targetUniqueId.invoke(target);
        if (!(maybe instanceof Optional)) return null;
        final Object id = ((Optional<?>) maybe).orElse(null);
        return (id instanceof UUID) ? Log.playerAvatarUrl((UUID) id) : null;
    }

    private static String text(Object value) {
        if (value == null) return "(unknown)";
        final String s = String.valueOf(value);
        return Strings.isBlank(s) ? "(unknown)" : s;
    }
}
