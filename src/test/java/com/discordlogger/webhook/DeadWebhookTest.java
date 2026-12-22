package com.discordlogger.webhook;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * When a webhook is written off, and -- more importantly -- when it is not.
 *
 * <p>A deleted webhook used to be reported and then sent to again, so one dead URL
 * produced a failure per event for as long as the server ran: 9,417 of 9,421 send
 * failures in the live metrics, around 280 every half hour, all day. The destination is
 * now written off on the first 404.
 *
 * <p>Which makes the inverse the expensive mistake. Writing a destination off because
 * of a rate limit, a Discord outage or a dropped connection would silence logging that
 * was working perfectly, and nothing short of a reload would bring it back -- a quieter
 * and worse failure than the noisy one being fixed. So the cases that must NOT write a
 * webhook off outnumber the one that must.
 */
class DeadWebhookTest {

    @Test
    @DisplayName("404 is the only status that writes a webhook off")
    void onlyNotFoundIsPermanent() {
        assertTrue(WebhookQueue.isPermanentlyGone(404),
                "Discord answers 404 when the webhook has been deleted");
    }

    @Test
    @DisplayName("a rate limit is a wait, not a death")
    void rateLimitIsNotPermanent() {
        assertFalse(WebhookQueue.isPermanentlyGone(429));
    }

    @Test
    @DisplayName("Discord having a bad day does not write the webhook off")
    void serverErrorsAreNotPermanent() {
        for (int status : new int[]{500, 502, 503, 504}) {
            assertFalse(WebhookQueue.isPermanentlyGone(status), "HTTP " + status);
        }
    }

    @Test
    @DisplayName("a network failure does not write the webhook off")
    void networkFailureIsNotPermanent() {
        // DiscordWebhook.post reports an unreachable host as status 0.
        assertFalse(WebhookQueue.isPermanentlyGone(0));
    }

    @Test
    @DisplayName("other 4xx do not write the webhook off")
    void otherClientErrorsAreNotPermanent() {
        // 401/403 mean the token is wrong and 400 means the payload was; all are worth
        // reporting, none means the destination has stopped existing.
        for (int status : new int[]{400, 401, 403, 405}) {
            assertFalse(WebhookQueue.isPermanentlyGone(status), "HTTP " + status);
        }
    }

    @Test
    @DisplayName("a health readout is not dead unless it says so")
    void healthDefaultsToAlive() {
        // The four-argument constructor is what every existing caller uses. If it
        // defaulted the other way, status and doctor would report healthy webhooks as
        // deleted and tell admins to replace URLs that work.
        assertFalse(new WebhookQueue.Health("1234", 0, 1000, 0L).gone());
        assertTrue(new WebhookQueue.Health("1234", 0, 1000, 0L, true).gone());
    }
}
