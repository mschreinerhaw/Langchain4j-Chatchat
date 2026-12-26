package com.chatchat.api.enterprise.controller;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DesktopLoginChallengeTest {
    @Test void webImagesExpireIndependentlyAndAreSingleUse() {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(Instant.EPOCH);
        var store = new DesktopLoginChallenge(clock, mock(SecureRandom.class));
        var first = store.create("web", "", null, 120, 4);
        assertEquals(120, first.expiresInSeconds());
        assertFalse(first.png().isBlank());
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(1));
        var second = store.create("web", "", null, 120, 4);
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(120));
        assertFalse(store.accept(first.id(), "web", "", "AAAA"));
        assertTrue(store.accept(second.id(), "web", "", "aaaa"));
        assertFalse(store.accept(second.id(), "web", "", "AAAA"));
    }

    @Test void refreshAndFailedAttemptInvalidateOldCode() {
        var store = new DesktopLoginChallenge(Clock.systemUTC(), mock(SecureRandom.class));
        var first = store.create("web", "", null, 30, 4);
        var second = store.create("web", "", first.id(), 30, 4);
        assertFalse(store.accept(first.id(), "web", "", "AAAA"));
        assertFalse(store.accept(second.id(), "web", "", "BBBB"));
        assertFalse(store.accept(second.id(), "web", "", "AAAA"));
        var desktop = store.create("desktop", "user");
        assertTrue(store.accept(desktop.id(), "desktop", "user", "AAAAAA"));
    }
}
