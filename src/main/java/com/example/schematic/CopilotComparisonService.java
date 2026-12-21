package com.example.schematic;

import com.github.copilot.CopilotClient;
import com.github.copilot.CopilotSession;
import com.github.copilot.generated.rpc.AccountGetQuotaParams;
import com.github.copilot.generated.rpc.AccountGetQuotaResult;
import com.github.copilot.generated.rpc.SessionQuotaSnapshot;
import com.github.copilot.generated.rpc.TokenAuthInfo;
import com.github.copilot.generated.AssistantMessageEvent;
import com.github.copilot.generated.AssistantUsageEvent;
import com.github.copilot.generated.AssistantUsageQuotaSnapshot;
import com.github.copilot.rpc.Attachment;
import com.github.copilot.rpc.CopilotClientOptions;
import com.github.copilot.rpc.MessageOptions;
import com.github.copilot.rpc.ModelInfo;
import com.github.copilot.rpc.PermissionHandler;
import com.github.copilot.rpc.ResumeSessionConfig;
import com.github.copilot.rpc.SessionConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Compares PDF schematics using a Copilot model.
 */
public final class CopilotComparisonService {
    public static final String DEFAULT_MODEL = "gemini-4-neon";
    public static final String DEFAULT_PROMPT_FILE = "system-prompt.txt";
    public static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(20);
    private static final String DEFAULT_USER_KEY = "__default__";
    private static final Map<String, CreditUsage> lastResponseCredits = new ConcurrentHashMap<>();

    private final String model;
    private final Path promptPath;
    private final Duration timeout;

    public CopilotComparisonService(String model, Path promptPath) throws IOException {
        this(model, promptPath, DEFAULT_TIMEOUT);
    }

    public CopilotComparisonService(String model, Path promptPath, Duration timeout) throws IOException {
        this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model;
        this.promptPath = promptPath.toAbsolutePath().normalize();
        if (timeout == null || timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("Timeout must be positive.");
        }
        this.timeout = timeout;
        loadSystemPrompt(this.promptPath);
    }

    public Duration timeout() {
        return timeout;
    }

    public String model() {
        return model;
    }

    public Path promptPath() {
        return promptPath;
    }

    public String systemPrompt() throws IOException {
        return Files.readString(promptPath, StandardCharsets.UTF_8);
    }

    public void saveSystemPrompt(String prompt) throws IOException {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("The system prompt cannot be empty.");
        }
        Path temporary = Files.createTempFile(promptPath.getParent(), ".system-prompt-", ".tmp");
        try {
            Files.writeString(temporary, prompt, StandardCharsets.UTF_8);
            Files.move(temporary, promptPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    public String compare(Path promis, Path eplan) throws Exception {
        return compare(promis, eplan, null);
    }

    private static CopilotClient newClient(String githubToken) {
        if (githubToken == null || githubToken.isBlank()) {
            return new CopilotClient();
        }
        return new CopilotClient(new CopilotClientOptions()
                .setGitHubToken(githubToken)
                .setUseLoggedInUser(false));
    }

    private static String normalizeUserKey(String userKey) {
        return userKey == null || userKey.isBlank() ? DEFAULT_USER_KEY : userKey;
    }

    public List<ModelOption> listModels() throws Exception {
        return listModels(null);
    }

    public List<ModelOption> listModels(String githubToken) throws Exception {
        try (CopilotClient client = newClient(githubToken)) {
            client.start().get(60, java.util.concurrent.TimeUnit.SECONDS);
            return client.listModels().get(60, java.util.concurrent.TimeUnit.SECONDS).stream()
                    .map(CopilotComparisonService::modelOption).toList();
        }
    }

    public record ModelOption(String id, String name, boolean vision, boolean available) {}

    static ModelOption modelOption(ModelInfo info) {
        boolean fusion = "auto".equals(info.getId());
        // The router can accept images even when its catalog entry reports no vision capability.
        boolean vision = fusion || (info.getCapabilities() != null
                && info.getCapabilities().getSupports() != null
                && info.getCapabilities().getSupports().isVision());
        boolean available = info.getPolicy() == null || "enabled".equals(info.getPolicy().getState());
        return new ModelOption(info.getId(),
                fusion ? "Copilot Fusion (Auto)"
                        : info.getName() == null || info.getName().isBlank() ? info.getId() : info.getName(),
                vision, available);
    }

    static void validateModel(String selectedModel, List<ModelInfo> models) {
        ModelOption option = models.stream().filter(info -> selectedModel.equals(info.getId()))
                .findFirst().map(CopilotComparisonService::modelOption)
                .orElseThrow(() -> new IllegalArgumentException("The selected model is not available for this Copilot account."));
        if (!option.available()) {
            throw new IllegalArgumentException("The selected model is disabled by your Copilot policy.");
        }
        if (!option.vision()) {
            throw new IllegalArgumentException("The selected model does not support image input.");
        }
    }

    public String compare(Path promis, Path eplan, String selectedModel) throws Exception {
        return startConversation(promis, eplan, selectedModel).result();
    }

    public record CreditUsage(long used, long limit, double remainingPercent, boolean unlimited, String resetDate) {}
    public record ComparisonResponse(String result, String sessionId, String model, CreditUsage credits) {}
    public record FollowUpResponse(String result, CreditUsage credits) {}

    public CreditUsage credits() throws Exception {
        return credits(null, null);
    }

    public CreditUsage credits(String userKey, String githubToken) throws Exception {
        CreditUsage fromLastResponse = lastResponseCredits.get(normalizeUserKey(userKey));
        if (fromLastResponse != null) {
            return fromLastResponse;
        }
        try (CopilotClient client = newClient(githubToken)) {
            client.start().get(60, java.util.concurrent.TimeUnit.SECONDS);
            return readCredits(client, githubToken);
        }
    }

    static CreditUsage readCredits(CopilotClient client) throws Exception {
        return readCredits(client, null);
    }

    static CreditUsage readCredits(CopilotClient client, String githubToken) throws Exception {
        var result = freshQuota(client, githubToken);
        if (result == null || result.quotaSnapshots() == null) {
            return null;
        }
        var snapshot = result.quotaSnapshots().get("premium_interactions");
        if (snapshot == null) {
            return null;
        }
        long used = snapshot.usedRequests() == null ? 0 : snapshot.usedRequests();
        long limit = snapshot.entitlementRequests() == null ? 0 : snapshot.entitlementRequests();
        double remaining = snapshot.remainingPercentage() != null ? snapshot.remainingPercentage()
                : limit <= 0 ? 100 : Math.max(0, Math.min(100, 100.0 - used * 100.0 / limit));
        // account.getQuota() copies timestamp_utc into resetDate, which is when the snapshot was read.
        // VS Code shows quota_reset_date: premium credits reset at 00:00 UTC on the 1st of each month.
        return new CreditUsage(used, limit, remaining, Boolean.TRUE.equals(snapshot.isUnlimitedEntitlement()),
                monthlyResetDate());
    }

    private static AccountGetQuotaResult freshQuota(CopilotClient client, String githubToken) throws Exception {
        String token = (githubToken != null && !githubToken.isBlank()) ? githubToken : currentToken(client);
        if (token != null) {
            try {
                // A token lookup bypasses the CLI user cache. The no-argument call returns the last snapshot.
                return client.getRpc().account.getQuota(new AccountGetQuotaParams(null, token))
                        .get(30, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception ex) {
                System.err.println("Unable to refresh Copilot credits from the account; using the cached snapshot.");
            }
        }
        return client.getRpc().account.getQuota().get(30, java.util.concurrent.TimeUnit.SECONDS);
    }

    private static String currentToken(CopilotClient client) {
        try {
            var auth = client.getRpc().account.getCurrentAuth().get(30, java.util.concurrent.TimeUnit.SECONDS);
            if (auth == null || auth.authInfo() == null) {
                return null;
            }
            Object info = auth.authInfo();
            if (info instanceof TokenAuthInfo tokenAuth && tokenAuth.getToken() != null && !tokenAuth.getToken().isBlank()) {
                return tokenAuth.getToken();
            }
            if (info instanceof Map<?, ?> map && map.get("token") instanceof String token && !token.isBlank()) {
                return token;
            }
        } catch (Exception ex) {
            System.err.println("Unable to resolve the signed-in account for a live credit refresh.");
        }
        return null;
    }

    static String monthlyResetDate() {
        var nextMonth = java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC)
                .withDayOfMonth(1)
                .plusMonths(1)
                .truncatedTo(java.time.temporal.ChronoUnit.DAYS);
        return nextMonth.toString();
    }

    static CreditUsage fromResponseHeader(Map<String, AssistantUsageQuotaSnapshot> snapshots) {
        AssistantUsageQuotaSnapshot snapshot = firstOf(snapshots, "premium_interactions", "premium_models", "chat");
        if (snapshot == null) {
            return null;
        }
        long used = snapshot.usedRequests() == null ? 0 : snapshot.usedRequests();
        long limit = snapshot.entitlementRequests() == null ? 0 : snapshot.entitlementRequests();
        return new CreditUsage(used, limit, remainingPercent(snapshot.remainingPercentage(), used, limit),
                Boolean.TRUE.equals(snapshot.isUnlimitedEntitlement()) || limit < 0,
                resetLabel(snapshot.resetDate()));
    }

    static CreditUsage fromSessionSnapshot(Map<String, SessionQuotaSnapshot> snapshots) {
        SessionQuotaSnapshot snapshot = firstOf(snapshots, "premium_interactions", "premium_models", "chat");
        if (snapshot == null) {
            return null;
        }
        long used = snapshot.usedRequests() == null ? 0 : Math.round(snapshot.usedRequests());
        long limit = snapshot.entitlementRequests() == null ? 0 : Math.round(snapshot.entitlementRequests());
        return new CreditUsage(used, limit, remainingPercent(snapshot.remainingPercentage(), used, limit),
                Boolean.TRUE.equals(snapshot.isUnlimitedEntitlement()) || limit < 0,
                resetLabel(snapshot.resetDateEpochMs()));
    }

    private static <T> T firstOf(Map<String, T> snapshots, String... keys) {
        if (snapshots == null) {
            return null;
        }
        for (String key : keys) {
            T snapshot = snapshots.get(key);
            if (snapshot != null) {
                return snapshot;
            }
        }
        return null;
    }

    private static double remainingPercent(Double reported, long used, long limit) {
        if (reported == null) {
            return limit <= 0 ? 100 : Math.max(0, Math.min(100, 100.0 - used * 100.0 / limit));
        }
        if (reported >= 0 && reported <= 1 && limit > 0) {
            double fromCounts = Math.max(0, Math.min(100, 100.0 - used * 100.0 / limit));
            if (Math.abs(fromCounts - reported * 100) < Math.abs(fromCounts - reported)) {
                return reported * 100;
            }
        }
        return reported;
    }

    private static String resetLabel(java.time.OffsetDateTime reset) {
        if (reset != null) {
            var utc = reset.withOffsetSameInstant(java.time.ZoneOffset.UTC);
            if (utc.getDayOfMonth() == 1 && utc.toLocalTime().equals(java.time.LocalTime.MIDNIGHT)) {
                return utc.truncatedTo(java.time.temporal.ChronoUnit.DAYS).toString();
            }
        }
        return monthlyResetDate();
    }

    private static String resetLabel(Double epochMs) {
        if (epochMs != null && epochMs > 0) {
            long millis = epochMs > 10_000_000_000d ? epochMs.longValue() : Math.round(epochMs * 1000);
            return resetLabel(java.time.Instant.ofEpochMilli(millis).atOffset(java.time.ZoneOffset.UTC));
        }
        return monthlyResetDate();
    }

    private static CreditUsage readSessionCredits(CopilotSession session) {
        try {
            var result = session.getRpc().quota.get().get(30, java.util.concurrent.TimeUnit.SECONDS);
            return result == null ? null : fromSessionSnapshot(result.snapshots());
        } catch (Exception ex) {
            System.err.println("Unable to read quota from the last Copilot response.");
            return null;
        }
    }

    private CreditUsage publishResponseCredits(CopilotSession session, CopilotClient client,
                                                CreditUsage fromHeader, PdfComparison.Listener listener,
                                                String userKey, String githubToken) throws Exception {
        CreditUsage usage = fromHeader != null ? fromHeader : readSessionCredits(session);
        if (usage == null) {
            return publishCredits(client, listener, userKey, githubToken);
        }
        lastResponseCredits.put(normalizeUserKey(userKey), usage);
        if (listener != null) {
            listener.credits(usage.used(), usage.limit(), usage.remainingPercent(), usage.unlimited(), usage.resetDate());
        }
        return usage;
    }

    private CreditUsage publishCredits(CopilotClient client, PdfComparison.Listener listener,
                                       String userKey, String githubToken) throws Exception {
        CreditUsage usage;
        try {
            usage = readCredits(client, githubToken);
        } catch (Exception ex) {
            System.err.println("Unable to refresh Copilot credits: " + rootMessage(ex));
            return null;
        }
        if (usage != null) {
            lastResponseCredits.put(normalizeUserKey(userKey), usage);
            if (listener != null) {
                listener.credits(usage.used(), usage.limit(), usage.remainingPercent(), usage.unlimited(), usage.resetDate());
            }
        }
        return usage;
    }

    public ComparisonResponse startConversation(Path promis, Path eplan, String selectedModel) throws Exception {
        return startConversation(promis, eplan, selectedModel, null);
    }

    public ComparisonResponse startConversation(Path promis, Path eplan, String selectedModel, String userPrompt) throws Exception {
        return startConversation(promis, eplan, selectedModel, userPrompt, null, null);
    }

    public ComparisonResponse startConversation(Path promis, Path eplan, String selectedModel, String userPrompt,
                                                String userKey, String githubToken) throws Exception {
        return startConversation(promis, eplan, selectedModel, userPrompt, new PdfComparison.Listener() {
            public void mapped(PdfComparison.Mapping mapping) {}
            public void compared(PdfComparison.Entry entry, String result) {}
        }, userKey, githubToken);
    }

    ComparisonResponse startConversation(Path promis, Path eplan, String selectedModel, String userPrompt,
                                         PdfComparison.Listener listener) throws Exception {
        return startConversation(promis, eplan, selectedModel, userPrompt, listener, null, null);
    }

    ComparisonResponse startConversation(Path promis, Path eplan, String selectedModel, String userPrompt,
                                         PdfComparison.Listener listener, String userKey, String githubToken) throws Exception {
        if ((promis == null) != (eplan == null) || (promis == null && userPrompt == null)) {
            throw new IllegalArgumentException("Provide both schematic PDFs or a user prompt.");
        }
        String systemPrompt = loadSystemPrompt(promptPath);
        String effectiveModel = selectedModel == null ? model : selectedModel;

        if (promis != null) {
            try (var original = PdfComparison.open(promis, "PROMIS");
                 var migrated = PdfComparison.open(eplan, "EPLAN")) {
                // Validate both documents before starting any model requests.
            }
        }
        try (CopilotClient client = newClient(githubToken)) {
            client.start().get();
            if (selectedModel != null || promis != null) {
                validateModel(effectiveModel, client.listModels().get(60, java.util.concurrent.TimeUnit.SECONDS));
            }
            AtomicReference<CreditUsage> latestCredits = new AtomicReference<>();
            if (promis == null) {
                var session = client.createSession(buildSessionConfig().setModel(effectiveModel)).get();
                AtomicReference<CreditUsage> fromHeader = new AtomicReference<>();
                String result = sendMessage(session, new MessageOptions().setPrompt(buildUserPrompt(systemPrompt, userPrompt)), fromHeader);
                latestCredits.set(publishResponseCredits(session, client, fromHeader.get(), listener, userKey, githubToken));
                return new ComparisonResponse(result, session.getSessionId(), effectiveModel, latestCredits.get());
            }
            AtomicReference<CopilotSession> conversation = new AtomicReference<>();
            String result = PdfComparison.compare(promis, eplan, systemPrompt, userPrompt, (prompt, images) -> {
                CopilotSession session = conversation.get();
                if (session == null) {
                    session = client.createSession(buildSessionConfig().setModel(effectiveModel)).get();
                    conversation.set(session);
                }
                MessageOptions message = new MessageOptions().setPrompt(prompt);
                if (!images.isEmpty()) {
                    message.setAttachments(images.stream()
                            .map(path -> new Attachment("file", path.toString(), path.getFileName().toString())).toList());
                }
                AtomicReference<CreditUsage> fromHeader = new AtomicReference<>();
                String response = sendMessage(session, message, fromHeader);
                latestCredits.set(publishResponseCredits(session, client, fromHeader.get(), listener, userKey, githubToken));
                return response;
            }, listener);
            CopilotSession session = conversation.get();
            if (session == null) {
                session = client.createSession(buildSessionConfig().setModel(effectiveModel)).get();
            }
            AtomicReference<CreditUsage> fromHeader = new AtomicReference<>();
            sendMessage(session, new MessageOptions().setPrompt(
                    "The following is the completed PDF comparison report. Retain it as conversation context; "
                    + "reply only READY. The original PDFs and their rendered page images remain available locally at "
                    + promis.getParent() + " and " + eplan.getParent() + ". Do not claim to have inspected a page "
                    + "without visual evidence.\n\n" + result), fromHeader);
            latestCredits.set(publishResponseCredits(session, client, fromHeader.get(), listener, userKey, githubToken));
            return new ComparisonResponse(result, session.getSessionId(), effectiveModel, latestCredits.get());
        }
    }

    public ComparisonResponse comparePair(Path promisImage, Path eplanImage, int promisPage, int eplanPage,
                                          String selectedModel, String userPrompt) throws Exception {
        return comparePair(promisImage, eplanImage, promisPage, eplanPage, selectedModel, userPrompt, null, null);
    }

    public ComparisonResponse comparePair(Path promisImage, Path eplanImage, int promisPage, int eplanPage,
                                          String selectedModel, String userPrompt,
                                          String userKey, String githubToken) throws Exception {
        if (promisPage < 1 || eplanPage < 1 || promisImage == null || eplanImage == null
                || !Files.isRegularFile(promisImage) || !Files.isRegularFile(eplanImage)) {
            throw new IllegalArgumentException("The rendered pages for this pair are no longer available.");
        }
        String systemPrompt = loadSystemPrompt(promptPath);
        String effectiveModel = selectedModel == null || selectedModel.isBlank() ? model : selectedModel;
        String prompt = systemPrompt
                + "\n\nCompare the two attached rendered PDF pages only. The first is PROMIS PDF page "
                + promisPage + "; the second is EPLAN PDF page " + eplanPage + ". "
                + "Verify visually that they are the same circuit before comparing. "
                + "If they are not equivalent, or if any important detail is unclear, give a REVIEW verdict. "
                + "Do not claim to have checked other pages."
                + (userPrompt == null || userPrompt.isBlank() ? "" : "\n\nAdditional user request:\n" + userPrompt);
        try (CopilotClient client = newClient(githubToken)) {
            client.start().get();
            validateModel(effectiveModel, client.listModels().get(60, java.util.concurrent.TimeUnit.SECONDS));
            var session = client.createSession(buildSessionConfig().setModel(effectiveModel)).get();
            MessageOptions message = new MessageOptions().setPrompt(prompt).setAttachments(List.of(
                    new Attachment("file", promisImage.toString(), promisImage.getFileName().toString()),
                    new Attachment("file", eplanImage.toString(), eplanImage.getFileName().toString())));
            AtomicReference<CreditUsage> fromHeader = new AtomicReference<>();
            String result = sendMessage(session, message, fromHeader);
            String section = "### PROMIS PDF page " + promisPage + " / EPLAN PDF page " + eplanPage
                    + "\n\n" + result.trim() + "\n\n";
            return new ComparisonResponse(section, session.getSessionId(), effectiveModel,
                    publishResponseCredits(session, client, fromHeader.get(), null, userKey, githubToken));
        }
    }

    public FollowUpResponse followUp(String sessionId, String conversationModel, String userPrompt) throws Exception {
        return followUp(sessionId, conversationModel, userPrompt, null, null);
    }

    public FollowUpResponse followUp(String sessionId, String conversationModel, String userPrompt,
                                     String userKey, String githubToken) throws Exception {
        String prompt = buildUserPrompt(loadSystemPrompt(promptPath), userPrompt)
                + "\n\nUse the conversation so far and any previously generated PDF comparison report. "
                + "Do not claim to have visually checked a page unless you have inspected it. "
                + "Return a complete, updated response, not just a description of the changes.";
        try (CopilotClient client = newClient(githubToken)) {
            client.start().get();
            var session = client.resumeSession(sessionId, new ResumeSessionConfig()
                    .setModel(conversationModel)
                    .setContinuePendingWork(false)
                    .setOnPermissionRequest(PermissionHandler.APPROVE_ALL)).get();
            AtomicReference<CreditUsage> fromHeader = new AtomicReference<>();
            String result = sendMessage(session, new MessageOptions().setPrompt(prompt), fromHeader);
            return new FollowUpResponse(result, publishResponseCredits(session, client, fromHeader.get(), null, userKey, githubToken));
        }
    }

    static String buildUserPrompt(String systemPrompt, String userPrompt) {
        if (userPrompt == null || userPrompt.isBlank()) {
            throw new IllegalArgumentException("The user prompt cannot be empty.");
        }
        return systemPrompt + "\n\nUser request:\n" + userPrompt
                + "\n\nReturn a complete response in Markdown.";
    }

    private String sendMessage(CopilotSession session, MessageOptions message,
                               AtomicReference<CreditUsage> creditsOut) throws Exception {
        AtomicReference<String> responseText = new AtomicReference<>();
        try (var subscription = session.on(AssistantMessageEvent.class, event -> {
            String content = event.getData().content();
            if (content != null && !content.isBlank()) {
                responseText.set(content);
                System.out.println(content);
            }
        });
             var usage = session.on(AssistantUsageEvent.class, event -> {
                 if (creditsOut == null || event.getData() == null) {
                     return;
                 }
                 // This is the quota header from this model response, not the CLI user cache.
                 CreditUsage parsed = fromResponseHeader(event.getData().quotaSnapshots());
                 if (parsed != null) {
                     creditsOut.set(parsed);
                 }
             })) {
            session.sendAndWait(message, timeout.toMillis()).get();
        }
        if (creditsOut != null && creditsOut.get() == null) {
            CreditUsage fromSession = readSessionCredits(session);
            if (fromSession != null) {
                creditsOut.set(fromSession);
            }
        }
        if (responseText.get() == null || responseText.get().isBlank()) {
            throw new IllegalStateException(
                    "No text response was received. Check the model name, CLI authentication, and CLI output.");
        }
        return responseText.get();
    }

    // Keep the model configuration identical to the pre-frontend Main.java.
    SessionConfig buildSessionConfig() {
        return new SessionConfig()
                .setOnPermissionRequest(PermissionHandler.APPROVE_ALL)
                .setModel(model);
    }

    static String loadSystemPrompt(Path promptPath) throws IOException {
        if (!Files.isRegularFile(promptPath)) {
            throw new IllegalArgumentException("System prompt file not found: " + promptPath);
        }
        String systemPrompt = Files.readString(promptPath, StandardCharsets.UTF_8).trim();
        if (systemPrompt.isBlank()) {
            throw new IllegalArgumentException("The system prompt file is empty: " + promptPath);
        }
        return systemPrompt;
    }

    static boolean isSupportedPdf(String fileName) {
        return fileName.toLowerCase(Locale.ROOT).endsWith(".pdf");
    }

    static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }
}
