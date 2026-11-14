package com.example.schematic;

import com.github.copilot.CopilotClient;
import com.github.copilot.generated.AssistantMessageEvent;
import com.github.copilot.rpc.Attachment;
import com.github.copilot.rpc.MessageOptions;
import com.github.copilot.rpc.PermissionHandler;
import com.github.copilot.rpc.SessionConfig;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Scanner;

public class Main {
    private static final String DEFAULT_MODEL = "grok-4.7";
    private static final String DEFAULT_PROMPT_FILE = "system-prompt.txt";

    public static void main(String[] args) {
        try (Scanner scanner = new Scanner(System.in, StandardCharsets.UTF_8)) {
            System.out.println("=== PROMIS vs EPLAN Schematic Validator — Pilot ===");
            System.out.println("Model default: " + DEFAULT_MODEL);
            System.out.println();

            Path promis = askForFile(scanner, "Path to original PROMIS image");
            Path eplan = askForFile(scanner, "Path to migrated EPLAN image");

            System.out.print("System prompt file [" + DEFAULT_PROMPT_FILE + "]: ");
            String promptInput = scanner.nextLine().trim();
            Path promptPath = Path.of(promptInput.isEmpty() ? DEFAULT_PROMPT_FILE : promptInput)
                    .toAbsolutePath().normalize();

            if (!Files.isRegularFile(promptPath)) {
                throw new IllegalArgumentException("System prompt file not found: " + promptPath);
            }

            System.out.print("Copilot model [" + DEFAULT_MODEL + "]: ");
            String modelInput = scanner.nextLine().trim();
            String model = modelInput.isEmpty() ? DEFAULT_MODEL : modelInput;

            String systemPrompt = Files.readString(promptPath, StandardCharsets.UTF_8).trim();
            if (systemPrompt.isBlank()) {
                throw new IllegalArgumentException("The system prompt file is empty: " + promptPath);
            }

            String prompt = systemPrompt
                    + "\n\nThe attached images are provided in this order:\n"
                    + "1. Original PROMIS schematic.\n"
                    + "2. Migrated EPLAN schematic.\n"
                    + "Compare them using the instructions above. Do not claim to have checked details that are not visually verifiable.";

            System.out.println();
            System.out.println("PROMIS : " + promis);
            System.out.println("EPLAN  : " + eplan);
            System.out.println("Prompt : " + promptPath);
            System.out.println("Model  : " + model);
            System.out.println();
            System.out.println("Starting Copilot SDK and submitting both images...");
            System.out.println("This may take some time for detailed schematics.");
            System.out.println();

            final String[] responseText = {null};

            try (CopilotClient client = new CopilotClient()) {
                client.start().get();

                var session = client.createSession(
                        new SessionConfig()
                                .setOnPermissionRequest(PermissionHandler.APPROVE_ALL)
                                .setModel(model)
                ).get();

                session.on(AssistantMessageEvent.class, event -> {
                    String content = event.getData().content();
                    if (content != null && !content.isBlank()) {
                        responseText[0] = content;
                        System.out.println(content);
                    }
                });

                session.sendAndWait(new MessageOptions()
                        .setPrompt(prompt)
                        .setAttachments(List.of(
                                new Attachment("file", promis.toString(), promis.getFileName().toString()),
                                new Attachment("file", eplan.toString(), eplan.getFileName().toString())
                        )),900000
                ).get();
            }

            if (responseText[0] == null || responseText[0].isBlank()) {
                System.err.println("No text response was received. Check the model name, CLI authentication, and CLI output.");
                System.exit(2);
            }

            Path output = Path.of("comparison-result.txt").toAbsolutePath().normalize();
            Files.writeString(output, responseText[0], StandardCharsets.UTF_8);
            System.out.println();
            System.out.println("Result saved to: " + output);
        } catch (Exception ex) {
            System.err.println();
            System.err.println("Pilot failed: " + rootMessage(ex));
            System.err.println();
            System.err.println("Check that:");
            System.err.println("- `copilot` works in a new terminal and you are signed in.");
            System.err.println("- The selected model name is accepted by Copilot CLI/SDK.");
            System.err.println("- Both image paths point to readable PNG/JPG files.");
            System.err.println("- The model supports image input in the SDK.");
            System.exit(1);
        }
    }

    private static Path askForFile(Scanner scanner, String label) {
        while (true) {
            System.out.print(label + ": ");
            String input = scanner.nextLine().trim();
            if (input.isEmpty()) {
                System.out.println("Please enter a file path.");
                continue;
            }
            try {
                Path path = Path.of(input.replaceAll("^\"|\"$", "")).toAbsolutePath().normalize();
                if (!Files.isRegularFile(path)) {
                    System.out.println("File not found. Please check the path and try again.");
                    continue;
                }
                String lower = path.getFileName().toString().toLowerCase();
                if (!(lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".gif"))) {
                    System.out.println("Use a PNG, JPG, JPEG, or GIF image for this pilot.");
                    continue;
                }
                return path;
            } catch (Exception ex) {
                System.out.println("Invalid path. Try again.");
            }
        }
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }
}
