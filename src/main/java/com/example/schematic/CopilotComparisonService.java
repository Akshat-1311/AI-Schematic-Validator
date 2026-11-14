package com.example.schematic;

import com.github.copilot.CopilotClient;
import com.github.copilot.CopilotSession;
import com.github.copilot.generated.AssistantMessageEvent;
import com.github.copilot.rpc.Attachment;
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
import java.util.concurrent.atomic.AtomicReference;

/**
 * Sends both schematic images plus the original comparison prompt to a Copilot model.
 */
public final class CopilotComparisonService {
    public static final String DEFAULT_MODEL = "grok-4.7";
    public static final String DEFAULT_PROMPT_FILE = "system-prompt.txt";
    public static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(20);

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

    public List<ModelOption> listModels() throws Exception {
        try (CopilotClient client = new CopilotClient()) {
            client.start().get(60, java.util.concurrent.TimeUnit.SECONDS);
            return client.listModels().get(60, java.util.concurrent.TimeUnit.SECONDS).stream()
                    .map(CopilotComparisonService::modelOption).toList();
        }
    }

    public record ModelOption(String id, String name, boolean vision, boolean available) {}

    static ModelOption modelOption(ModelInfo info) {
        boolean vision = info.getCapabilities() != null
                && info.getCapabilities().getSupports() != null
                && info.getCapabilities().getSupports().isVision();
        boolean available = info.getPolicy() == null || "enabled".equals(info.getPolicy().getState());
        return new ModelOption(info.getId(),
                info.getName() == null || info.getName().isBlank() ? info.getId() : info.getName(),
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

    public record ComparisonResponse(String result, String sessionId, String model) {}

    public ComparisonResponse startConversation(Path promis, Path eplan, String selectedModel) throws Exception {
        return startConversation(promis, eplan, selectedModel, null);
    }

    public ComparisonResponse startConversation(Path promis, Path eplan, String selectedModel, String userPrompt) throws Exception {
        if ((promis == null) != (eplan == null) || (promis == null && userPrompt == null)) {
            throw new IllegalArgumentException("Provide both schematic images or a user prompt.");
        }
        String systemPrompt = loadSystemPrompt(promptPath);
        MessageOptions message;
        if (promis == null) {
            message = new MessageOptions().setPrompt(buildUserPrompt(systemPrompt, userPrompt));
        } else {
            message = buildMessage(systemPrompt, promis, eplan);
            if (userPrompt != null) {
                message.setPrompt(buildUserPrompt(message.getPrompt(), userPrompt));
            }
        }
        String effectiveModel = selectedModel == null ? model : selectedModel;

        try (CopilotClient client = new CopilotClient()) {
            client.start().get();
            if (selectedModel != null) {
                validateModel(selectedModel, client.listModels().get(60, java.util.concurrent.TimeUnit.SECONDS));
            }
            var session = client.createSession(buildSessionConfig().setModel(effectiveModel)).get();
            return new ComparisonResponse(sendMessage(session, message), session.getSessionId(), effectiveModel);
        }
    }

    public String followUp(String sessionId, String conversationModel, String userPrompt) throws Exception {
        String prompt = buildUserPrompt(loadSystemPrompt(promptPath), userPrompt)
                + "\n\nUse the conversation so far and any previously attached schematics. "
                + "Return a complete, updated response, not just a description of the changes.";
        try (CopilotClient client = new CopilotClient()) {
            client.start().get();
            var session = client.resumeSession(sessionId, new ResumeSessionConfig()
                    .setModel(conversationModel)
                    .setContinuePendingWork(false)
                    .setOnPermissionRequest(PermissionHandler.APPROVE_ALL)).get();
            return sendMessage(session, new MessageOptions().setPrompt(prompt));
        }
    }

    static String buildUserPrompt(String systemPrompt, String userPrompt) {
        if (userPrompt == null || userPrompt.isBlank()) {
            throw new IllegalArgumentException("The user prompt cannot be empty.");
        }
        return systemPrompt + "\n\nUser request:\n" + userPrompt
                + "\n\nReturn a complete response in Markdown.";
    }

    private String sendMessage(CopilotSession session, MessageOptions message) throws Exception {
        AtomicReference<String> responseText = new AtomicReference<>();
        try (var subscription = session.on(AssistantMessageEvent.class, event -> {
            String content = event.getData().content();
            if (content != null && !content.isBlank()) {
                responseText.set(content);
                System.out.println(content);
            }
        })) {
            session.sendAndWait(message, timeout.toMillis()).get();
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

    static MessageOptions buildMessage(String systemPrompt, Path promis, Path eplan) {
        return new MessageOptions()
                .setPrompt(buildPrompt(systemPrompt))
                .setAttachments(List.of(
                        new Attachment("file", promis.toString(), promis.getFileName().toString()),
                        new Attachment("file", eplan.toString(), eplan.getFileName().toString())
                ));
    }

    static String buildPrompt(String systemPrompt) {
        return systemPrompt
                + "\n\nThe attached images are provided in this order:\n"
                + "1. Original PROMIS schematic.\n"
                + "2. Migrated EPLAN schematic.\n"
                + "Compare them using the instructions above. Do not claim to have checked details that are not visually verifiable.";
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

    static boolean isSupportedImage(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".gif");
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
