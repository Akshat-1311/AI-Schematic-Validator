package com.example.schematic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages GitHub OAuth browser login, CSRF state verification, and encrypted persistent sessions.
 */
public final class GitHubAuthManager {
    public static final String SESSION_COOKIE = "schematic_session";
    public static final String DEFAULT_AUTH_STORE = "auth-sessions.json";
    private static final long SESSION_TTL_SECONDS = Duration.ofDays(30).toSeconds();
    private static final long STATE_TTL_SECONDS = Duration.ofMinutes(10).toSeconds();
    private static final long REFRESH_WINDOW_SECONDS = Duration.ofMinutes(5).toSeconds();
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();

    public record OAuthConfig(String clientId, String clientSecret, String redirectUri, Path storePath) {
        public boolean isDeviceFlowConfigured() {
            return clientId != null && !clientId.isBlank();
        }

        public boolean isRedirectConfigured() {
            return isDeviceFlowConfigured()
                    && clientSecret != null && !clientSecret.isBlank()
                    && redirectUri != null && !redirectUri.isBlank();
        }

        public boolean isConfigured() {
            return isDeviceFlowConfigured();
        }

        public boolean isSecureCookie() {
            return redirectUri != null && redirectUri.toLowerCase().startsWith("https://");
        }
    }

    public record DeviceFlowChallenge(
            String flowId,
            String userCode,
            String verificationUri,
            int expiresIn,
            int intervalSeconds) {}

    public record DevicePollResult(
            String status,
            AuthSession session,
            String error,
            int intervalSeconds) {}

    private static final class PendingDeviceFlow {
        final String deviceCode;
        final long expiresAt;
        volatile int intervalSeconds;

        PendingDeviceFlow(String deviceCode, long expiresAt, int intervalSeconds) {
            this.deviceCode = deviceCode;
            this.expiresAt = expiresAt;
            this.intervalSeconds = intervalSeconds;
        }
    }

    public record AuthSession(
            String sessionId,
            String login,
            String name,
            String avatarUrl,
            String accessToken,
            String refreshToken,
            long createdAt,
            long accessTokenExpiresAt,
            long sessionExpiresAt) {

        public Map<String, Object> publicUser() {
            Map<String, Object> user = new LinkedHashMap<>();
            user.put("login", login);
            user.put("name", name == null || name.isBlank() ? login : name);
            if (avatarUrl != null && !avatarUrl.isBlank()) {
                user.put("avatarUrl", avatarUrl);
            }
            return user;
        }
    }

    private final OAuthConfig config;
    private final HttpClient httpClient;
    private final Map<String, AuthSession> sessions = new ConcurrentHashMap<>();
    private final Map<String, Long> pendingStates = new ConcurrentHashMap<>();
    private final Map<String, PendingDeviceFlow> pendingDeviceFlows = new ConcurrentHashMap<>();
    private final Object storeLock = new Object();

    public GitHubAuthManager(OAuthConfig config) {
        this.config = config;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .build();
        loadSessions();
    }

    public OAuthConfig config() {
        return config;
    }

    public boolean isConfigured() {
        return config.isConfigured();
    }

    public boolean isRedirectConfigured() {
        return config.isRedirectConfigured();
    }

    public DeviceFlowChallenge startDeviceFlow() throws IOException, InterruptedException {
        if (!config.isDeviceFlowConfigured()) {
            throw new IllegalStateException(
                    "GitHub OAuth is not configured. Set GITHUB_CLIENT_ID (or --github-client-id).");
        }
        pruneExpiredDeviceFlows();
        String form = "client_id=" + urlEncode(config.clientId())
                + "&scope=" + urlEncode("read:user");
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://github.com/login/device/code"))
                .timeout(Duration.ofSeconds(20))
                .header("Accept", "application/json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("User-Agent", "GrokSchematicPilot")
                .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("GitHub device code endpoint returned HTTP " + response.statusCode() + ".");
        }
        JsonNode payload = JSON.readTree(response.body());
        String deviceCode = text(payload, "device_code");
        String userCode = text(payload, "user_code");
        String verificationUri = text(payload, "verification_uri");
        if (deviceCode == null || userCode == null || verificationUri == null) {
            String desc = text(payload, "error_description");
            String err = text(payload, "error");
            throw new IllegalStateException("Unable to start GitHub device login: "
                    + (desc != null && !desc.isBlank() ? desc
                    : err != null ? err : "ensure Device Flow is enabled on your GitHub OAuth App."));
        }
        int expiresIn = payload.path("expires_in").asInt(900);
        int interval = Math.max(5, payload.path("interval").asInt(5));
        String flowId = randomToken(24);
        long expiresAt = Instant.now().getEpochSecond() + expiresIn;
        pendingDeviceFlows.put(flowId, new PendingDeviceFlow(deviceCode, expiresAt, interval));
        return new DeviceFlowChallenge(flowId, userCode, verificationUri, expiresIn, interval);
    }

    public DevicePollResult pollDeviceFlow(String flowId) throws IOException, InterruptedException {
        if (!config.isDeviceFlowConfigured()) {
            return new DevicePollResult("error", null, "GitHub OAuth is not configured on the server.", 5);
        }
        if (flowId == null || flowId.isBlank()) {
            return new DevicePollResult("expired", null, "Login request expired. Please start again.", 5);
        }
        PendingDeviceFlow flow = pendingDeviceFlows.get(flowId);
        if (flow == null || flow.expiresAt <= Instant.now().getEpochSecond()) {
            pendingDeviceFlows.remove(flowId);
            return new DevicePollResult("expired", null, "The GitHub login code expired. Please sign in again.", 5);
        }

        String form = "client_id=" + urlEncode(config.clientId())
                + "&device_code=" + urlEncode(flow.deviceCode)
                + "&grant_type=" + urlEncode("urn:ietf:params:oauth:grant-type:device_code");
        JsonNode payload = postTokenRequest(form);
        String accessToken = text(payload, "access_token");
        if (accessToken != null && !accessToken.isBlank()) {
            pendingDeviceFlows.remove(flowId);
            AuthSession session = createSessionFromTokenPayload(payload, accessToken);
            return new DevicePollResult("complete", session, null, flow.intervalSeconds);
        }
        String err = text(payload, "error");
        if ("authorization_pending".equals(err)) {
            return new DevicePollResult("pending", null, null, flow.intervalSeconds);
        }
        if ("slow_down".equals(err)) {
            int nextInterval = payload.has("interval") && payload.get("interval").isInt()
                    ? Math.max(flow.intervalSeconds + 5, payload.get("interval").asInt())
                    : flow.intervalSeconds + 5;
            flow.intervalSeconds = nextInterval;
            return new DevicePollResult("pending", null, null, nextInterval);
        }
        pendingDeviceFlows.remove(flowId);
        if ("expired_token".equals(err)) {
            return new DevicePollResult("expired", null, "The GitHub login code expired. Please sign in again.", flow.intervalSeconds);
        }
        if ("access_denied".equals(err)) {
            return new DevicePollResult("denied", null, "GitHub authorization was cancelled.", flow.intervalSeconds);
        }
        String desc = text(payload, "error_description");
        return new DevicePollResult("error", null,
                desc != null && !desc.isBlank() ? desc : (err != null ? "GitHub login failed: " + err : "GitHub login failed."),
                flow.intervalSeconds);
    }

    public String createAuthorizationUrl() {
        if (!config.isRedirectConfigured()) {
            throw new IllegalStateException(
                    "GitHub OAuth redirect flow is not configured. Set GITHUB_CLIENT_ID, GITHUB_CLIENT_SECRET, and GITHUB_REDIRECT_URI.");
        }
        pruneExpiredStates();
        String state = randomToken(32);
        pendingStates.put(state, Instant.now().getEpochSecond() + STATE_TTL_SECONDS);
        return "https://github.com/login/oauth/authorize"
                + "?client_id=" + urlEncode(config.clientId())
                + "&redirect_uri=" + urlEncode(config.redirectUri())
                + "&scope=" + urlEncode("read:user")
                + "&state=" + urlEncode(state);
    }

    public AuthSession completeAuthorization(String code, String state) throws IOException, InterruptedException {
        if (!config.isRedirectConfigured()) {
            throw new IllegalStateException("GitHub OAuth redirect flow is not configured on the server.");
        }
        if (code == null || code.isBlank() || state == null || state.isBlank()) {
            throw new IllegalArgumentException("Missing OAuth code or state from GitHub.");
        }
        Long stateExpiry = pendingStates.remove(state);
        if (stateExpiry == null || stateExpiry < Instant.now().getEpochSecond()) {
            throw new IllegalArgumentException("Login state expired or invalid. Please sign in again.");
        }

        String form = "client_id=" + urlEncode(config.clientId())
                + "&client_secret=" + urlEncode(config.clientSecret())
                + "&code=" + urlEncode(code)
                + "&redirect_uri=" + urlEncode(config.redirectUri());
        JsonNode tokenPayload = postTokenRequest(form);
        String accessToken = text(tokenPayload, "access_token");
        if (accessToken == null || accessToken.isBlank()) {
            String desc = text(tokenPayload, "error_description");
            String err = text(tokenPayload, "error");
            throw new IllegalStateException("GitHub login failed: "
                    + (desc != null && !desc.isBlank() ? desc : err != null ? err : "no access token returned."));
        }
        return createSessionFromTokenPayload(tokenPayload, accessToken);
    }

    private AuthSession createSessionFromTokenPayload(JsonNode tokenPayload, String accessToken)
            throws IOException, InterruptedException {
        String refreshToken = text(tokenPayload, "refresh_token");
        long now = Instant.now().getEpochSecond();
        long expiresIn = tokenPayload.has("expires_in") && tokenPayload.get("expires_in").isNumber()
                ? tokenPayload.get("expires_in").asLong() : 0;
        long accessTokenExpiresAt = expiresIn > 0 ? now + expiresIn : 0;

        JsonNode user = fetchGitHubUser(accessToken);
        String login = text(user, "login");
        if (login == null || login.isBlank()) {
            throw new IllegalStateException("Unable to read your GitHub username after login.");
        }
        String name = text(user, "name");
        String avatarUrl = text(user, "avatar_url");

        String sessionId = randomToken(32);
        AuthSession session = new AuthSession(
                sessionId, login, name, avatarUrl, accessToken, refreshToken,
                now, accessTokenExpiresAt, now + SESSION_TTL_SECONDS);
        sessions.put(sessionId, session);
        saveSessions();
        return session;
    }

    public AuthSession resolveSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        AuthSession session = sessions.get(sessionId);
        if (session == null) {
            return null;
        }
        long now = Instant.now().getEpochSecond();
        if (session.sessionExpiresAt() <= now) {
            sessions.remove(sessionId, session);
            saveSessions();
            return null;
        }
        if (session.accessTokenExpiresAt() > 0 && session.accessTokenExpiresAt() - REFRESH_WINDOW_SECONDS <= now) {
            if (session.refreshToken() != null && !session.refreshToken().isBlank() && config.isRedirectConfigured()) {
                AuthSession refreshed = refreshAccessToken(session);
                if (refreshed != null) {
                    return refreshed;
                }
            }
            if (session.accessTokenExpiresAt() <= now) {
                sessions.remove(sessionId, session);
                saveSessions();
                return null;
            }
        }
        return session;
    }

    public void logout(String sessionId) {
        if (sessionId != null && sessions.remove(sessionId) != null) {
            saveSessions();
        }
    }

    public String sessionCookieHeader(String sessionId) {
        StringBuilder cookie = new StringBuilder();
        cookie.append(SESSION_COOKIE).append('=').append(sessionId)
                .append("; Path=/; HttpOnly; SameSite=Lax; Max-Age=").append(SESSION_TTL_SECONDS);
        if (config.isSecureCookie()) {
            cookie.append("; Secure");
        }
        return cookie.toString();
    }

    public String clearCookieHeader() {
        StringBuilder cookie = new StringBuilder();
        cookie.append(SESSION_COOKIE).append("=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0");
        if (config.isSecureCookie()) {
            cookie.append("; Secure");
        }
        return cookie.toString();
    }

    public static String extractSessionId(String cookieHeader) {
        if (cookieHeader == null || cookieHeader.isBlank()) {
            return null;
        }
        for (String part : cookieHeader.split(";")) {
            String trimmed = part.trim();
            int eq = trimmed.indexOf('=');
            if (eq > 0 && trimmed.substring(0, eq).trim().equals(SESSION_COOKIE)) {
                String value = trimmed.substring(eq + 1).trim();
                return value.isEmpty() ? null : value;
            }
        }
        return null;
    }

    private AuthSession refreshAccessToken(AuthSession existing) {
        try {
            String form = "client_id=" + urlEncode(config.clientId())
                    + "&client_secret=" + urlEncode(config.clientSecret())
                    + "&grant_type=refresh_token"
                    + "&refresh_token=" + urlEncode(existing.refreshToken());
            JsonNode payload = postTokenRequest(form);
            String newAccess = text(payload, "access_token");
            if (newAccess == null || newAccess.isBlank()) {
                return null;
            }
            String newRefresh = text(payload, "refresh_token");
            long now = Instant.now().getEpochSecond();
            long expiresIn = payload.has("expires_in") && payload.get("expires_in").isNumber()
                    ? payload.get("expires_in").asLong() : 0;
            AuthSession updated = new AuthSession(
                    existing.sessionId(),
                    existing.login(),
                    existing.name(),
                    existing.avatarUrl(),
                    newAccess,
                    newRefresh != null && !newRefresh.isBlank() ? newRefresh : existing.refreshToken(),
                    existing.createdAt(),
                    expiresIn > 0 ? now + expiresIn : 0,
                    existing.sessionExpiresAt());
            sessions.put(updated.sessionId(), updated);
            saveSessions();
            return updated;
        } catch (Exception ex) {
            System.err.println("Unable to refresh GitHub OAuth token for " + existing.login() + ": " + ex.getMessage());
            return null;
        }
    }

    private JsonNode postTokenRequest(String formBody) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://github.com/login/oauth/access_token"))
                .timeout(Duration.ofSeconds(20))
                .header("Accept", "application/json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("User-Agent", "GrokSchematicPilot")
                .POST(HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("GitHub token endpoint returned HTTP " + response.statusCode() + ".");
        }
        return JSON.readTree(response.body());
    }

    private JsonNode fetchGitHubUser(String accessToken) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://api.github.com/user"))
                .timeout(Duration.ofSeconds(20))
                .header("Accept", "application/vnd.github+json")
                .header("Authorization", "Bearer " + accessToken)
                .header("User-Agent", "GrokSchematicPilot")
                .GET()
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("GitHub user lookup failed with HTTP " + response.statusCode() + ".");
        }
        return JSON.readTree(response.body());
    }

    private void loadSessions() {
        Path storePath = config.storePath();
        if (storePath == null || !Files.isRegularFile(storePath)) {
            return;
        }
        synchronized (storeLock) {
            try {
                JsonNode root = JSON.readTree(Files.readString(storePath, StandardCharsets.UTF_8));
                JsonNode list = root == null ? null : root.get("sessions");
                if (list == null || !list.isArray()) {
                    return;
                }
                long now = Instant.now().getEpochSecond();
                for (JsonNode item : list) {
                    long sessionExpiresAt = item.path("sessionExpiresAt").asLong(0);
                    if (sessionExpiresAt <= now) {
                        continue;
                    }
                    String sessionId = text(item, "sessionId");
                    String login = text(item, "login");
                    String encryptedAccess = text(item, "accessTokenEnc");
                    if (sessionId == null || login == null || encryptedAccess == null) {
                        continue;
                    }
                    String accessToken = decrypt(encryptedAccess);
                    String encryptedRefresh = text(item, "refreshTokenEnc");
                    String refreshToken = encryptedRefresh == null ? null : decrypt(encryptedRefresh);
                    sessions.put(sessionId, new AuthSession(
                            sessionId,
                            login,
                            text(item, "name"),
                            text(item, "avatarUrl"),
                            accessToken,
                            refreshToken,
                            item.path("createdAt").asLong(now),
                            item.path("accessTokenExpiresAt").asLong(0),
                            sessionExpiresAt));
                }
            } catch (Exception ex) {
                System.err.println("Unable to load saved auth sessions from " + storePath + ": " + ex.getMessage());
            }
        }
    }

    private void saveSessions() {
        Path storePath = config.storePath();
        if (storePath == null) {
            return;
        }
        synchronized (storeLock) {
            try {
                Path normalized = storePath.toAbsolutePath().normalize();
                if (normalized.getParent() != null) {
                    Files.createDirectories(normalized.getParent());
                }
                long now = Instant.now().getEpochSecond();
                var list = new java.util.ArrayList<Map<String, Object>>();
                for (AuthSession session : sessions.values()) {
                    if (session.sessionExpiresAt() <= now) {
                        continue;
                    }
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("sessionId", session.sessionId());
                    entry.put("login", session.login());
                    if (session.name() != null) {
                        entry.put("name", session.name());
                    }
                    if (session.avatarUrl() != null) {
                        entry.put("avatarUrl", session.avatarUrl());
                    }
                    entry.put("accessTokenEnc", encrypt(session.accessToken()));
                    if (session.refreshToken() != null && !session.refreshToken().isBlank()) {
                        entry.put("refreshTokenEnc", encrypt(session.refreshToken()));
                    }
                    entry.put("createdAt", session.createdAt());
                    entry.put("accessTokenExpiresAt", session.accessTokenExpiresAt());
                    entry.put("sessionExpiresAt", session.sessionExpiresAt());
                    list.add(entry);
                }
                String serialized = JSON.writerWithDefaultPrettyPrinter()
                        .writeValueAsString(Map.of("version", 1, "sessions", list));
                Path temp = Files.createTempFile(normalized.getParent(), ".auth-sessions-", ".tmp");
                try {
                    Files.writeString(temp, serialized, StandardCharsets.UTF_8);
                    try {
                        Files.move(temp, normalized, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException ex) {
                        Files.move(temp, normalized, StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally {
                    Files.deleteIfExists(temp);
                }
            } catch (Exception ex) {
                System.err.println("Unable to persist auth sessions to " + storePath + ": " + ex.getMessage());
            }
        }
    }

    private SecretKeySpec storageKey() throws Exception {
        String seed = (config.clientSecret() != null && !config.clientSecret().isBlank())
                ? config.clientSecret()
                : ((config.clientId() != null ? config.clientId() : "") + ":" + System.getProperty("user.name", "user"));
        byte[] hash = MessageDigest.getInstance("SHA-256")
                .digest(("GrokSchematicPilot:auth-store:" + seed).getBytes(StandardCharsets.UTF_8));
        return new SecretKeySpec(hash, "AES");
    }

    private String encrypt(String plaintext) throws Exception {
        byte[] iv = new byte[GCM_IV_BYTES];
        RANDOM.nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, storageKey(), new GCMParameterSpec(GCM_TAG_BITS, iv));
        byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        byte[] combined = new byte[iv.length + ciphertext.length];
        System.arraycopy(iv, 0, combined, 0, iv.length);
        System.arraycopy(ciphertext, 0, combined, iv.length, ciphertext.length);
        return Base64.getEncoder().encodeToString(combined);
    }

    private String decrypt(String encoded) throws Exception {
        byte[] combined = Base64.getDecoder().decode(encoded);
        if (combined.length <= GCM_IV_BYTES) {
            throw new IllegalArgumentException("Corrupted encrypted token.");
        }
        byte[] iv = new byte[GCM_IV_BYTES];
        byte[] ciphertext = new byte[combined.length - GCM_IV_BYTES];
        System.arraycopy(combined, 0, iv, 0, GCM_IV_BYTES);
        System.arraycopy(combined, GCM_IV_BYTES, ciphertext, 0, ciphertext.length);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, storageKey(), new GCMParameterSpec(GCM_TAG_BITS, iv));
        return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
    }

    private void pruneExpiredStates() {
        long now = Instant.now().getEpochSecond();
        pendingStates.entrySet().removeIf(entry -> entry.getValue() < now);
    }

    private void pruneExpiredDeviceFlows() {
        long now = Instant.now().getEpochSecond();
        pendingDeviceFlows.entrySet().removeIf(entry -> entry.getValue().expiresAt <= now);
    }

    private static String randomToken(int byteCount) {
        byte[] bytes = new byte[byteCount];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String text(JsonNode node, String field) {
        JsonNode child = node == null ? null : node.get(field);
        return child != null && child.isTextual() ? child.textValue() : null;
    }
}
