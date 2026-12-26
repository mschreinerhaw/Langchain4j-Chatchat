package com.chatchat.api.enterprise.controller;

import java.awt.Color;
import java.awt.Font;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.Clock;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;

/** Short-lived, single-attempt challenges scoped to the selected credential provider and account. */
final class DesktopLoginChallenge {
    private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private final SecureRandom random;
    private final Map<UUID, Entry> pending = new HashMap<>();

    private final Clock clock;

    DesktopLoginChallenge() { this(Clock.systemUTC(), new SecureRandom()); }
    DesktopLoginChallenge(Clock clock, SecureRandom random) {
        this.clock = clock;
        this.random = random;
    }

    Challenge create(String provider, String username) {
        return create(provider, username, null, 120, 6);
    }

    Challenge create(String provider, String username, UUID previous, int ttlSeconds, int length) {
        StringBuilder code = new StringBuilder(length);
        for (int i = 0; i < length; i++) code.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        UUID id = UUID.randomUUID();
        String png = image(code.toString());
        synchronized (pending) {
            Instant now = clock.instant();
            pending.remove(previous);
            pending.values().removeIf(entry -> !entry.expires().isAfter(now));
            if (pending.size() >= 4096) throw new IllegalStateException("验证码服务繁忙，请稍后重试");
            pending.put(id, new Entry(provider, username, code.toString(), now.plusSeconds(ttlSeconds)));
            return new Challenge(id, png, ttlSeconds);
        }
    }

    boolean accept(UUID id, String provider, String username, String answer) {
        Entry entry;
        synchronized (pending) { entry = pending.remove(id); }
        return entry != null && entry.expires().isAfter(clock.instant()) && entry.provider().equals(provider)
            && entry.username().equals(username) && answer != null && answer.length() <= 12
            && entry.code().equals(answer.strip().toUpperCase(Locale.ROOT));
    }

    private String image(String code) {
        var image = new BufferedImage(172, 48, BufferedImage.TYPE_INT_RGB);
        var canvas = image.createGraphics();
        try {
            canvas.setColor(new Color(234, 241, 248));
            canvas.fillRect(0, 0, 172, 48);
            canvas.setColor(new Color(123, 154, 183));
            for (int i = 0; i < 9; i++) canvas.drawLine(random.nextInt(172), random.nextInt(48),
                random.nextInt(172), random.nextInt(48));
            canvas.setFont(new Font(Font.MONOSPACED, Font.BOLD, 24));
            canvas.setColor(new Color(25, 58, 89));
            for (int i = 0; i < code.length(); i++) canvas.drawString(code.substring(i, i + 1), (i * 2 + 1) * 86 / code.length() - 7, 28 + random.nextInt(10));
            var bytes = new ByteArrayOutputStream();
            if (!ImageIO.write(image, "png", bytes)) throw new IOException("PNG unavailable");
            return Base64.getEncoder().encodeToString(bytes.toByteArray());
        } catch (IOException failure) {
            throw new IllegalStateException("验证码暂不可用", failure);
        } finally {
            canvas.dispose();
        }
    }

    record Challenge(UUID id, String png, int expiresInSeconds) {}
    private record Entry(String provider, String username, String code, Instant expires) {}
}
