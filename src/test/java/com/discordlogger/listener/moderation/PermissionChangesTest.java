package com.discordlogger.listener.moderation;

import com.discordlogger.util.Compat;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

/**
 * Covers the parts of the LuckPerms bridge a compiler cannot reach.
 *
 * <p>Every call into LuckPerms goes through {@link Class#forName}, so nothing here is
 * type-checked at build time: a wrong class name does not fail the build, it makes
 * {@code subscribe()} log one warning and the feature quietly never fire. These tests
 * cover the two halves that can be checked without the plugin on the classpath — the
 * shape of the names, and that its absence is survivable.
 */
class PermissionChangesTest {

    @Test
    @DisplayName("the nested API types use binary names, which Class.forName requires")
    void nestedNamesUseDollar() {
        // Action.Source and Action.Target are nested interfaces. Written with a dot,
        // Class.forName throws and the whole feature falls into the warning branch --
        // installed LuckPerms, no logging, one line in the console. Easy to write,
        // impossible to spot by reading.
        assertEquals(PermissionChanges.ACTION_CLASS + "$Source",
                PermissionChanges.SOURCE_CLASS);
        assertEquals(PermissionChanges.ACTION_CLASS + "$Target",
                PermissionChanges.TARGET_CLASS);
    }

    @Test
    @DisplayName("every name looked up belongs to the LuckPerms API package")
    void namesAreLuckPermsApi() {
        final String[] names = {
                Compat.LUCKPERMS_PROVIDER,
                PermissionChanges.EVENT_BUS_CLASS,
                PermissionChanges.LOG_EVENT_CLASS,
                PermissionChanges.ACTION_CLASS,
                PermissionChanges.SOURCE_CLASS,
                PermissionChanges.TARGET_CLASS,
        };
        for (String name : names) {
            assertTrue(name.startsWith("net.luckperms.api."),
                    name + " is not in the LuckPerms API package");
        }
    }

    @Test
    @DisplayName("the gate string and the config key are the ones in use elsewhere")
    void keysMatchTheConfig() {
        // The config key is restated in Compat.unavailableFeatures and in the gate
        // inside handle(). config.yml shipping a key nothing reads is caught by
        // validate-config-generator.py; this pins the spelling on this side.
        assertEquals("log.moderation.permission.enabled", PermissionChanges.CONFIG_KEY);
        assertEquals("net.luckperms.api.LuckPermsProvider", Compat.LUCKPERMS_PROVIDER);
    }

    @Test
    @DisplayName("without LuckPerms it reports unavailable and subscribes to nothing")
    void absentPluginIsSurvivable() {
        // The test classpath has no LuckPerms, which is the same position two servers
        // in ten are in. Subscribing must be a no-op there, not an exception out of
        // EventRegistry.registerAll -- that would take the whole plugin down over one
        // optional log category.
        assertFalse(PermissionChanges.available(), "LuckPerms is not a test dependency");
        final PermissionChanges changes = new PermissionChanges(null);
        assertFalse(changes.subscribe(), "nothing to subscribe to");
        assertDoesNotThrow(changes::unsubscribe, "unsubscribing a subscription that never existed");
    }

    @Test
    @DisplayName("an event it cannot read never throws back into LuckPerms' dispatch")
    void handlerSwallowsEverything() {
        // handle() runs inside LuckPerms' own event dispatch. Anything escaping it --
        // a renamed method, a null, a future API shape -- would break somebody's
        // permission change, which is a far worse outcome than a missing log line.
        final PermissionChanges changes = new PermissionChanges(null);
        assertDoesNotThrow(() -> changes.handle(new Object()));
        assertDoesNotThrow(() -> changes.handle(null));
    }

    @Test
    @DisplayName("the title names what was actually changed")
    void titleFollowsTheTargetType() {
        // LuckPerms reports USER, GROUP or TRACK. A group edit titled "Player
        // Permissions Changed" would read as though someone's own access moved.
        assertEquals("Player Permissions Changed", PermissionChanges.title("USER"));
        assertEquals("Group Permissions Changed", PermissionChanges.title("GROUP"));
        assertEquals("Track Changed", PermissionChanges.title("TRACK"));
        // Anything unrecognised is read as a player, which is what every current
        // LuckPerms build reports for the common case.
        assertEquals("Player Permissions Changed", PermissionChanges.title(""));
        assertEquals("Player Permissions Changed", PermissionChanges.title(null));
    }
}
