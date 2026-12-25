package com.chatchat.mcpserver.admin;

import org.springframework.stereotype.Service;
import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.UUID;

/** Same lifetime and node scope as the admin sessions. Never send the answer in JSON. */
@Service
public final class AdminCaptcha {
    static final String PATH = "/api/v1/admin/auth/captcha";
    private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final int LIMIT = 2048;
    private static final long TTL = 120_000;
    private final SecureRandom random;
    private final Clock clock;
    private final LinkedHashMap<String, Entry> pending = new LinkedHashMap<>();
    private record Entry(String answer, long expires) {}
    public record Challenge(String id, String image) {}

    public AdminCaptcha() { this(new SecureRandom(), Clock.systemUTC()); }

    AdminCaptcha(SecureRandom random, Clock clock) {
        this.random = random;
        this.clock = clock;
    }

    public Challenge issue() throws IOException {
        String id = UUID.randomUUID().toString();
        StringBuilder answer = new StringBuilder(4);
        for (int i = 0; i < 4; i++) answer.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        String image = render(answer.toString());
        synchronized (pending) {
            long now = clock.millis();
            var oldest = pending.values().iterator();
            while (oldest.hasNext()) {
                if (oldest.next().expires() > now && pending.size() < LIMIT) break;
                oldest.remove();
            }
            pending.put(id, new Entry(answer.toString(), now + TTL));
        }
        return new Challenge(id, image);
    }

    public void verify(String id, String code) {
        Entry challenge;
        synchronized (pending) {
            challenge = pending.remove(id);
        }
        if (challenge == null || clock.millis() >= challenge.expires() || code == null
                || !code.matches("[a-zA-Z0-9]{4}") || !challenge.answer().equalsIgnoreCase(code))
            throw new IllegalArgumentException("验证码错误或已过期，请重新输入");
    }

    private String render(String code) throws IOException {
        BufferedImage image = new BufferedImage(280, 100, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(new Color(0xF5FAFF));
            g.fillRect(0, 0, 280, 100);
            g.setColor(new Color(0xA7D7EC));
            g.setStroke(new BasicStroke(2));
            for (int i = 0; i < 6; i++) g.drawLine(0, random.nextInt(100), 280, random.nextInt(100));
            for (int i = 0; i < 90; i++) g.fillOval(random.nextInt(280), random.nextInt(100), 3, 3);
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 52));
            for (int i = 0; i < code.length(); i++) {
                int x = 26 + 63 * i, y = 64 + random.nextInt(12);
                var original = g.getTransform();
                g.rotate(random.nextDouble() * .45 - .225, x + 18, y - 18);
                g.setColor(new Color(i % 2 == 0 ? 0x203F8D : 0x047E86));
                g.drawString(code.substring(i, i + 1), x, y);
                g.setTransform(original);
            }
        } finally {
            g.dispose();
        }
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes.toByteArray());
    }
}
