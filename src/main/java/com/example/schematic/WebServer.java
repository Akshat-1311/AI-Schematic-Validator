package com.example.schematic;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Serves the single-page frontend and its comparison, model, and prompt endpoints.
 */
public final class WebServer {
    public static final long DEFAULT_MAX_UPLOAD_BYTES = 50L * 1024 * 1024;
    static final String PROMIS_FIELD = "promis";
    static final String EPLAN_FIELD = "eplan";

    private static final Pattern STATIC_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");
    private static final Map<String, String> LIBRARY_RESOURCES = Map.of(
            "marked.js", "/META-INF/resources/webjars/marked/18.2.0/lib/marked.umd.js",
            "purify.js", "/META-INF/resources/webjars/dompurify/3.4.17/dist/purify.min.js");
    private static final Map<String, String> CONTENT_TYPES = Map.of(
            "html", "text/html; charset=utf-8",
            "css", "text/css; charset=utf-8",
            "js", "text/javascript; charset=utf-8",
            "svg", "image/svg+xml",
            "png", "image/png",
            "ico", "image/x-icon");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_PROMPT_REQUEST_BYTES = 1024 * 1024;
    private static final int MAX_USER_PROMPT_CHARS = 16000;
    private static final long CONVERSATION_IDLE_NANOS = Duration.ofHours(1).toNanos();

    private final HttpServer server;
    private final ExecutorService executor;
    private final CopilotComparisonService comparisonService;
    private final long maxUploadBytes;
    private final Map<String, Conversation> conversations = new ConcurrentHashMap<>();
    private final Map<String, Path> activeWorkDirs = new ConcurrentHashMap<>();
    private final ScheduledExecutorService conversationCleanup = Executors.newSingleThreadScheduledExecutor();

    private static final class Conversation {
        final String sessionId;
        final String model;
        final Path workDir;
        final ReentrantLock lock = new ReentrantLock();
        long lastUsed = System.nanoTime();

        Conversation(CopilotComparisonService.ComparisonResponse response, Path workDir) {
            this.sessionId = response.sessionId();
            this.model = response.model();
            this.workDir = workDir;
        }
    }

    public WebServer(InetSocketAddress address, CopilotComparisonService comparisonService, long maxUploadBytes) throws IOException {
        this.comparisonService = comparisonService;
        this.maxUploadBytes = maxUploadBytes;
        this.server = HttpServer.create(address, 0);
        this.executor = Executors.newFixedThreadPool(16);
        server.setExecutor(executor);
        server.createContext("/api/compare", this::handleCompare);
        server.createContext("/api/models", this::handleModels);
        server.createContext("/api/credits", this::handleCredits);
        server.createContext("/api/prompt", this::handlePrompt);
        server.createContext("/api/followup", this::handleFollowUp);
        server.createContext("/api/pair", this::handlePair);
        server.createContext("/api/image", this::handlePageImage);
        server.createContext("/", this::handleStatic);
    }

    public void start() {
        server.start();
        conversationCleanup.scheduleAtFixedRate(this::expireConversations, 5, 5, TimeUnit.MINUTES);
    }

    public void stop() {
        server.stop(0);
        conversationCleanup.shutdownNow();
        executor.shutdownNow();
        try {
            executor.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        conversations.values().forEach(conversation -> deleteRecursively(conversation.workDir));
        conversations.clear();
        activeWorkDirs.values().forEach(WebServer::deleteRecursively);
        activeWorkDirs.clear();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private void handleStatic(HttpExchange exchange) throws IOException {
        try (exchange) {
            String method = exchange.getRequestMethod();
            if (!method.equals("GET") && !method.equals("HEAD")) {
                exchange.getResponseHeaders().set("Allow", "GET, HEAD");
                sendJson(exchange, 405, Map.of("error", "Method not allowed."));
                return;
            }
            String path = exchange.getRequestURI().getPath();
            String name = path.equals("/") ? "index.html" : path.substring(1);
            if (!STATIC_NAME.matcher(name).matches()) {
                sendJson(exchange, 404, Map.of("error", "Not found."));
                return;
            }
            byte[] body;
            try (InputStream in = WebServer.class.getResourceAsStream(
                    LIBRARY_RESOURCES.getOrDefault(name, "/static/" + name))) {
                if (in == null) {
                    sendJson(exchange, 404, Map.of("error", "Not found."));
                    return;
                }
                body = in.readAllBytes();
            }
            String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "";
            exchange.getResponseHeaders().set("Content-Type", CONTENT_TYPES.getOrDefault(ext, "application/octet-stream"));
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            if (method.equals("HEAD")) {
                exchange.sendResponseHeaders(200, -1);
                return;
            }
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }

    private void handleModels(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!exchange.getRequestMethod().equals("GET")) {
                exchange.getResponseHeaders().set("Allow", "GET");
                sendJson(exchange, 405, Map.of("error", "Method not allowed. Use GET."));
                return;
            }
            try {
                sendJson(exchange, 200, Map.of("models", comparisonService.listModels(),
                        "defaultModel", comparisonService.model()));
            } catch (Exception ex) {
                sendJson(exchange, 502, Map.of("error",
                        "Unable to load Copilot models: " + CopilotComparisonService.rootMessage(ex)));
            }
        }
    }

    private void handleCredits(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!exchange.getRequestMethod().equals("GET")) {
                exchange.getResponseHeaders().set("Allow", "GET");
                sendJson(exchange, 405, Map.of("error", "Method not allowed. Use GET."));
                return;
            }
            try {
                CopilotComparisonService.CreditUsage credits = comparisonService.credits();
                if (credits == null) {
                    sendJson(exchange, 502, Map.of("error", "Premium interaction credits are not available for this account."));
                    return;
                }
                sendJson(exchange, 200, Map.of("credits", credits));
            } catch (Exception ex) {
                sendJson(exchange, 502, Map.of("error",
                        "Unable to load Copilot credits: " + CopilotComparisonService.rootMessage(ex)));
            }
        }
    }

    private static Map<String, Object> responseBody(String result, String conversationId,
                                                    CopilotComparisonService.CreditUsage credits) {
        var body = new LinkedHashMap<String, Object>();
        body.put("result", result);
        body.put("conversationId", conversationId);
        if (credits != null) {
            body.put("credits", credits);
        }
        return body;
    }

    private void handlePrompt(HttpExchange exchange) throws IOException {
        try (exchange) {
            String method = exchange.getRequestMethod();
            if (!method.equals("GET") && !method.equals("PUT")) {
                exchange.getResponseHeaders().set("Allow", "GET, PUT");
                sendJson(exchange, 405, Map.of("error", "Method not allowed. Use GET or PUT."));
                return;
            }
            if (method.equals("GET")) {
                String prompt;
                try {
                    prompt = comparisonService.systemPrompt();
                } catch (IOException ex) {
                    sendJson(exchange, 500, Map.of("error",
                            "Unable to load the system prompt: " + CopilotComparisonService.rootMessage(ex)));
                    return;
                }
                sendJson(exchange, 200, Map.of("prompt", prompt));
                return;
            }

            String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
            if (contentType == null || !contentType.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) {
                sendJson(exchange, 415, Map.of("error", "Use application/json to save the system prompt."));
                return;
            }
            byte[] body = exchange.getRequestBody().readNBytes(MAX_PROMPT_REQUEST_BYTES + 1);
            if (body.length > MAX_PROMPT_REQUEST_BYTES) {
                sendJson(exchange, 413, Map.of("error", "The prompt save request must not exceed 1 MB."));
                return;
            }
            JsonNode payload;
            try {
                payload = JSON.readTree(body);
            } catch (JsonProcessingException ex) {
                sendJson(exchange, 400, Map.of("error", "Invalid JSON. Provide a prompt string."));
                return;
            }
            JsonNode prompt = payload == null ? null : payload.get("prompt");
            if (prompt == null || !prompt.isTextual() || prompt.textValue().isBlank()) {
                sendJson(exchange, 400, Map.of("error", "Provide a non-empty prompt string."));
                return;
            }
            try {
                comparisonService.saveSystemPrompt(prompt.textValue());
            } catch (IOException ex) {
                sendJson(exchange, 500, Map.of("error",
                        "Unable to save the system prompt: " + CopilotComparisonService.rootMessage(ex)));
                return;
            }
            sendJson(exchange, 200, Map.of("message", "System prompt saved."));
        }
    }

    private void handleCompare(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!exchange.getRequestMethod().equals("POST")) {
                exchange.getResponseHeaders().set("Allow", "POST");
                sendJson(exchange, 405, Map.of("error", "Method not allowed. Use POST."));
                return;
            }

            Map<String, MultipartParser.Part> parts;
            try {
                String boundary = MultipartParser.boundary(exchange.getRequestHeaders().getFirst("Content-Type"));
                byte[] body = readBody(exchange);
                if (body == null) {
                    sendJson(exchange, 413, Map.of("error",
                            "Upload is too large. Limit is " + (maxUploadBytes / (1024 * 1024)) + " MB in total."));
                    return;
                }
                parts = MultipartParser.parse(body, boundary);
            } catch (IllegalArgumentException ex) {
                sendJson(exchange, 400, Map.of("error", ex.getMessage()));
                return;
            }

            MultipartParser.Part promptPart = parts.get("prompt");
            String userPrompt = promptPart == null ? null : new String(promptPart.data(), StandardCharsets.UTF_8);
            if (userPrompt != null && (promptPart.fileName() != null || userPrompt.isBlank()
                    || userPrompt.length() > MAX_USER_PROMPT_CHARS)) {
                sendJson(exchange, 400, Map.of("error", "Provide a non-empty user prompt of at most 16,000 characters."));
                return;
            }
            MultipartParser.Part promisPart = parts.get(PROMIS_FIELD);
            MultipartParser.Part eplanPart = parts.get(EPLAN_FIELD);
            boolean hasDocuments = promisPart != null || eplanPart != null;
            if (userPrompt == null || hasDocuments) {
                String validationError = validate(promisPart, "PROMIS");
                if (validationError == null) {
                    validationError = validate(eplanPart, "EPLAN");
                }
                if (validationError != null) {
                    sendJson(exchange, 400, Map.of("error", validationError));
                    return;
                }
            }
            MultipartParser.Part modelPart = parts.get("model");
            String selectedModel = modelPart == null ? null : new String(modelPart.data(), StandardCharsets.UTF_8);
            if (selectedModel != null && (selectedModel.isBlank() || selectedModel.length() > 200
                    || modelPart.fileName() != null)) {
                sendJson(exchange, 400, Map.of("error", "Invalid model selection."));
                return;
            }
            Path workDir = hasDocuments ? Files.createTempDirectory("schematic-compare-") : null;
            if (hasDocuments) {
                streamComparison(exchange, parts, selectedModel, userPrompt, workDir);
                return;
            }
            CopilotComparisonService.ComparisonResponse response = null;
            String error = null;
            int errorStatus = 500;
            try {
                Path promis = hasDocuments ? writeUpload(workDir.resolve(PROMIS_FIELD), promisPart) : null;
                Path eplan = hasDocuments ? writeUpload(workDir.resolve(EPLAN_FIELD), eplanPart) : null;
                response = comparisonService.startConversation(promis, eplan, selectedModel, userPrompt);
            } catch (IllegalArgumentException ex) {
                error = ex.getMessage();
                errorStatus = 400;
            } catch (Exception ex) {
                error = (userPrompt == null ? "Comparison failed: " : "Prompt failed: ")
                        + CopilotComparisonService.rootMessage(ex);
            } finally {
                if (response == null) {
                    deleteRecursively(workDir);
                }
            }
            if (error != null) {
                sendJson(exchange, errorStatus, Map.of("error", error));
            } else {
                String conversationId = UUID.randomUUID().toString();
                conversations.put(conversationId, new Conversation(response, workDir));
                MultipartParser.Part previousPart = parts.get("previousConversationId");
                if (previousPart != null && previousPart.data().length <= 100) {
                    releaseConversation(new String(previousPart.data(), StandardCharsets.UTF_8));
                }
                sendJson(exchange, 200, responseBody(response.result(), conversationId, response.credits()));
            }
        }
    }

    private record ImageView(int page, String image, String kind, String description) {}
    private record EntryView(ImageView promis, ImageView eplan, String status, String reason) {}

    private static ImageView imageView(String id, String side, PdfComparison.Diagram diagram) {
        return diagram == null ? null : new ImageView(diagram.page(),
                "api/image/" + id + "/" + side + "/" + diagram.page(), diagram.kind(), diagram.description());
    }

    private void streamComparison(HttpExchange exchange, Map<String, MultipartParser.Part> parts,
                                  String selectedModel, String userPrompt, Path workDir) throws IOException {
        String id = UUID.randomUUID().toString();
        boolean completed = false;
        try {
            Path promis;
            Path eplan;
            try {
                promis = writeUpload(workDir.resolve(PROMIS_FIELD), parts.get(PROMIS_FIELD));
                eplan = writeUpload(workDir.resolve(EPLAN_FIELD), parts.get(EPLAN_FIELD));
            } catch (IOException ex) {
                sendJson(exchange, 500, Map.of("error", "Unable to save the uploaded PDFs: "
                        + CopilotComparisonService.rootMessage(ex)));
                return;
            }
            activeWorkDirs.put(id, workDir);
            exchange.getResponseHeaders().set("Content-Type", "application/x-ndjson; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                try {
                    sendEvent(out, Map.of("type", "progress", "message",
                            "Classifying page structure and matching diagrams by device tags."));
                    var response = comparisonService.startConversation(promis, eplan, selectedModel, userPrompt,
                            new PdfComparison.Listener() {
                                public void progress(String message) throws IOException {
                                    sendEvent(out, Map.of("type", "progress", "message", message));
                                }

                                public void mapped(PdfComparison.Mapping mapping) throws IOException {
                                    var pairs = mapping.pairs().stream().map(entry -> new EntryView(
                                            imageView(id, PROMIS_FIELD, entry.promis()),
                                            imageView(id, EPLAN_FIELD, entry.eplan()),
                                            entry.status(), entry.reason())).toList();
                                    sendEvent(out, Map.of("type", "mapping", "pairs", pairs,
                                            "promisPages", mapping.promisPages().stream()
                                                    .map(page -> imageView(id, PROMIS_FIELD, page)).toList(),
                                            "eplanPages", mapping.eplanPages().stream()
                                                    .map(page -> imageView(id, EPLAN_FIELD, page)).toList()));
                                }

                                public void compared(PdfComparison.Entry entry, String result) throws IOException {
                                    sendEvent(out, Map.of("type", "comparison",
                                            "promisPage", entry.promis().page(), "eplanPage", entry.eplan().page(),
                                            "result", result));
                                }

                                public void credits(long used, long limit, double remainingPercent,
                                                    boolean unlimited, String resetDate) throws IOException {
                                    sendEvent(out, Map.of("type", "credits", "used", used, "limit", limit,
                                            "remainingPercent", remainingPercent, "unlimited", unlimited,
                                            "resetDate", resetDate == null ? "" : resetDate));
                                }
                            });
                    conversations.put(id, new Conversation(response, workDir));
                    var done = new LinkedHashMap<String, Object>();
                    done.put("type", "done");
                    done.put("result", response.result());
                    done.put("conversationId", id);
                    if (response.credits() != null) {
                        done.put("credits", response.credits());
                    }
                    sendEvent(out, done);
                    completed = true;
                    MultipartParser.Part previousPart = parts.get("previousConversationId");
                    if (previousPart != null && previousPart.data().length <= 100) {
                        releaseConversation(new String(previousPart.data(), StandardCharsets.UTF_8));
                    }
                } catch (Exception ex) {
                    sendEvent(out, Map.of("type", "error", "error",
                            "Comparison failed: " + CopilotComparisonService.rootMessage(ex)));
                }
            }
        } finally {
            activeWorkDirs.remove(id);
            if (!completed) {
                conversations.remove(id);
                deleteRecursively(workDir);
            }
        }
    }

    private static void sendEvent(OutputStream out, Map<String, ?> event) throws IOException {
        out.write(JSON.writeValueAsBytes(event));
        out.write('\n');
        out.flush();
    }

    private void handlePageImage(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!exchange.getRequestMethod().equals("GET")) {
                exchange.getResponseHeaders().set("Allow", "GET");
                sendJson(exchange, 405, Map.of("error", "Method not allowed. Use GET."));
                return;
            }
            String[] segments = exchange.getRequestURI().getPath().split("/");
            if (segments.length != 6 || !segments[3].matches("[0-9a-f-]{36}")
                    || !(segments[4].equals(PROMIS_FIELD) || segments[4].equals(EPLAN_FIELD))
                    || !segments[5].matches("[1-9][0-9]{0,8}")) {
                sendJson(exchange, 404, Map.of("error", "Image not found."));
                return;
            }
            Path workDir = activeWorkDirs.get(segments[3]);
            if (workDir == null) {
                Conversation conversation = conversations.get(segments[3]);
                workDir = conversation == null ? null : conversation.workDir;
            }
            Path image = workDir == null ? null : workDir.resolve(segments[4]).resolve("rendered-pages")
                    .resolve(segments[4] + "-page-" + segments[5] + ".png");
            if (image == null || !Files.isRegularFile(image)) {
                sendJson(exchange, 404, Map.of("error", "Image not found."));
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "image/png");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.sendResponseHeaders(200, Files.size(image));
            try (InputStream in = Files.newInputStream(image); OutputStream out = exchange.getResponseBody()) {
                in.transferTo(out);
            }
        }
    }

    private void handlePair(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!exchange.getRequestMethod().equals("POST")) {
                exchange.getResponseHeaders().set("Allow", "POST");
                sendJson(exchange, 405, Map.of("error", "Method not allowed. Use POST."));
                return;
            }
            String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
            if (contentType == null || !contentType.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) {
                sendJson(exchange, 415, Map.of("error", "Use application/json to compare one pair."));
                return;
            }
            byte[] body = exchange.getRequestBody().readNBytes(MAX_PROMPT_REQUEST_BYTES + 1);
            if (body.length > MAX_PROMPT_REQUEST_BYTES) {
                sendJson(exchange, 413, Map.of("error", "The pair request must not exceed 1 MB."));
                return;
            }
            JsonNode payload;
            try {
                payload = JSON.readTree(body);
            } catch (JsonProcessingException ex) {
                sendJson(exchange, 400, Map.of("error", "Invalid JSON. Provide the comparison id and page numbers."));
                return;
            }
            JsonNode id = payload == null ? null : payload.get("conversationId");
            JsonNode prompt = payload == null ? null : payload.get("prompt");
            JsonNode model = payload == null ? null : payload.get("model");
            Integer promisPage = pageNumber(payload == null ? null : payload.get("promisPage"));
            Integer eplanPage = pageNumber(payload == null ? null : payload.get("eplanPage"));
            if (id == null || !id.isTextual() || !id.textValue().matches("[0-9a-fA-F-]{36}")
                    || promisPage == null || eplanPage == null
                    || (prompt != null && !prompt.isNull() && (!prompt.isTextual()
                    || prompt.textValue().length() > MAX_USER_PROMPT_CHARS))
                    || (model != null && !model.isNull() && (!model.isTextual() || model.textValue().isBlank()
                    || model.textValue().length() > 200))) {
                sendJson(exchange, 400, Map.of("error",
                        "Provide the comparison id, both page numbers, and an optional prompt of at most 16,000 characters."));
                return;
            }
            Path workDir = activeWorkDirs.get(id.textValue());
            if (workDir == null) {
                Conversation conversation = conversations.get(id.textValue());
                workDir = conversation == null ? null : conversation.workDir;
            }
            Path promisImage = renderedPage(workDir, PROMIS_FIELD, promisPage);
            Path eplanImage = renderedPage(workDir, EPLAN_FIELD, eplanPage);
            if (promisImage == null || eplanImage == null) {
                sendJson(exchange, 410, Map.of("error",
                        "These rendered pages are no longer available. Compare the PDFs again."));
                return;
            }
            try {
                String userPrompt = prompt == null || prompt.isNull() ? null : prompt.textValue();
                String selectedModel = model == null || model.isNull() ? null : model.textValue();
                CopilotComparisonService.ComparisonResponse response = comparisonService.comparePair(
                        promisImage, eplanImage, promisPage, eplanPage, selectedModel, userPrompt);
                sendJson(exchange, 200, responseBody(response.result(), id.textValue(), response.credits()));
            } catch (IllegalArgumentException ex) {
                sendJson(exchange, 400, Map.of("error", CopilotComparisonService.rootMessage(ex)));
            } catch (Exception ex) {
                sendJson(exchange, 500, Map.of("error",
                        "Pair comparison failed: " + CopilotComparisonService.rootMessage(ex)));
            }
        }
    }

    private static Integer pageNumber(JsonNode node) {
        if (node == null || !node.isIntegralNumber()) {
            return null;
        }
        int page = node.intValue();
        return page >= 1 ? page : null;
    }

    private static Path renderedPage(Path workDir, String side, int page) {
        if (workDir == null) {
            return null;
        }
        Path directory = workDir.resolve(side).resolve("rendered-pages").normalize();
        Path image = directory.resolve(side + "-page-" + page + ".png").normalize();
        return image.startsWith(directory) && Files.isRegularFile(image) ? image : null;
    }

    private void handleFollowUp(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!exchange.getRequestMethod().equals("POST")) {
                exchange.getResponseHeaders().set("Allow", "POST");
                sendJson(exchange, 405, Map.of("error", "Method not allowed. Use POST."));
                return;
            }
            String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
            if (contentType == null || !contentType.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) {
                sendJson(exchange, 415, Map.of("error", "Use application/json to send a follow-up prompt."));
                return;
            }
            byte[] body = exchange.getRequestBody().readNBytes(MAX_PROMPT_REQUEST_BYTES + 1);
            if (body.length > MAX_PROMPT_REQUEST_BYTES) {
                sendJson(exchange, 413, Map.of("error", "The follow-up request must not exceed 1 MB."));
                return;
            }
            JsonNode payload;
            try {
                payload = JSON.readTree(body);
            } catch (JsonProcessingException ex) {
                sendJson(exchange, 400, Map.of("error", "Invalid JSON. Provide a conversationId and prompt."));
                return;
            }
            JsonNode id = payload == null ? null : payload.get("conversationId");
            JsonNode prompt = payload == null ? null : payload.get("prompt");
            if (id == null || !id.isTextual() || id.textValue().isBlank() || id.textValue().length() > 100
                    || prompt == null || !prompt.isTextual() || prompt.textValue().isBlank()
                    || prompt.textValue().length() > MAX_USER_PROMPT_CHARS) {
                sendJson(exchange, 400, Map.of("error",
                        "Provide a conversationId and a non-empty prompt of at most 16,000 characters."));
                return;
            }
            String conversationId = id.textValue();
            Conversation conversation = conversations.get(conversationId);
            if (conversation == null) {
                sendJson(exchange, 410, Map.of("error",
                        "This conversation is no longer available. Send your prompt again to start a new one, or compare the PDFs."));
                return;
            }
            if (!conversation.lock.tryLock()) {
                sendJson(exchange, 409, Map.of("error", "A response is already being generated for this conversation."));
                return;
            }
            try {
                if (conversations.get(conversationId) != conversation
                        || System.nanoTime() - conversation.lastUsed >= CONVERSATION_IDLE_NANOS) {
                    conversations.remove(conversationId, conversation);
                    deleteRecursively(conversation.workDir);
                    sendJson(exchange, 410, Map.of("error",
                            "This conversation has expired. Send your prompt again to start a new one, or compare the PDFs."));
                    return;
                }
                CopilotComparisonService.FollowUpResponse response;
                try {
                    response = comparisonService.followUp(conversation.sessionId, conversation.model, prompt.textValue());
                } catch (Exception ex) {
                    sendJson(exchange, 500, Map.of("error", "Follow-up failed: " + CopilotComparisonService.rootMessage(ex)));
                    return;
                }
                sendJson(exchange, 200, responseBody(response.result(), conversationId, response.credits()));
            } finally {
                conversation.lastUsed = System.nanoTime();
                conversation.lock.unlock();
            }
        }
    }

    private void releaseConversation(String id) {
        Conversation conversation = conversations.get(id);
        if (conversation != null && conversation.lock.tryLock()) {
            try {
                if (conversations.remove(id, conversation)) {
                    deleteRecursively(conversation.workDir);
                }
            } finally {
                conversation.lock.unlock();
            }
        }
    }

    private void expireConversations() {
        conversations.forEach((id, conversation) -> {
            if (conversation.lock.tryLock()) {
                try {
                    if (System.nanoTime() - conversation.lastUsed >= CONVERSATION_IDLE_NANOS
                            && conversations.remove(id, conversation)) {
                        deleteRecursively(conversation.workDir);
                    }
                } finally {
                    conversation.lock.unlock();
                }
            }
        });
    }

    /** Returns the request body, or {@code null} if it exceeds the upload limit. */
    private byte[] readBody(HttpExchange exchange) throws IOException {
        String length = exchange.getRequestHeaders().getFirst("Content-Length");
        if (length != null) {
            try {
                if (Long.parseLong(length.trim()) > maxUploadBytes) {
                    return null;
                }
            } catch (NumberFormatException ignored) {
                throw new IllegalArgumentException("Invalid Content-Length header.");
            }
        }
        try (InputStream in = exchange.getRequestBody()) {
            byte[] body = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, maxUploadBytes + 1));
            return body.length > maxUploadBytes ? null : body;
        }
    }

    private static String validate(MultipartParser.Part part, String label) {
        if (part == null || part.fileName() == null || part.fileName().isBlank()) {
            return "Please upload the " + label + " PDF.";
        }
        if (part.data().length == 0) {
            return "The " + label + " file is empty.";
        }
        if (!CopilotComparisonService.isSupportedPdf(part.fileName())) {
            return "The " + label + " file must be a PDF.";
        }
        return null;
    }

    private static Path writeUpload(Path dir, MultipartParser.Part part) throws IOException {
        Files.createDirectories(dir);
        Path file = dir.resolve(sanitizeFileName(part.fileName()));
        Files.write(file, part.data());
        return file;
    }

    static String sanitizeFileName(String original) {
        String base = original.replace('\\', '/');
        base = base.substring(base.lastIndexOf('/') + 1);
        String cleaned = base.replaceAll("[^A-Za-z0-9._-]", "_").replaceAll("^\\.+", "");
        return cleaned.isEmpty() ? "upload" : cleaned;
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null) {
            return;
        }
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best effort cleanup of temp uploads
                }
            });
        } catch (IOException ignored) {
            // best effort cleanup of temp uploads
        }
    }

    private static void sendJson(HttpExchange exchange, int status, Map<String, ?> payload) throws IOException {
        byte[] body = JSON.writeValueAsBytes(payload);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    public static void main(String[] args) throws Exception {
        String host = "127.0.0.1";
        int port = 8080;
        String model = CopilotComparisonService.DEFAULT_MODEL;
        String prompt = CopilotComparisonService.DEFAULT_PROMPT_FILE;
        Duration timeout = CopilotComparisonService.DEFAULT_TIMEOUT;
        for (int i = 0; i < args.length - 1; i += 2) {
            switch (args[i]) {
                case "--host" -> host = args[i + 1];
                case "--port" -> port = Integer.parseInt(args[i + 1]);
                case "--model" -> model = args[i + 1];
                case "--prompt" -> prompt = args[i + 1];
                case "--timeout-minutes" -> timeout = Duration.ofMinutes(Long.parseLong(args[i + 1]));
                default -> throw new IllegalArgumentException("Unknown option: " + args[i]);
            }
        }

        CopilotComparisonService service = new CopilotComparisonService(model, Path.of(prompt), timeout);
        WebServer web = new WebServer(new InetSocketAddress(host, port), service, DEFAULT_MAX_UPLOAD_BYTES);
        Runtime.getRuntime().addShutdownHook(new Thread(web::stop));
        web.start();

        System.out.println("=== PROMIS vs EPLAN Schematic Validator — Web ===");
        System.out.println("Model   : " + service.model());
        System.out.println("Mode    : PDF page matching and comparison");
        System.out.println("Prompt  : " + service.promptPath());
        System.out.println("Timeout : " + service.timeout().toMinutes() + " minutes");
        System.out.println("Open    : http://" + (host.equals("0.0.0.0") ? "localhost" : host) + ":" + web.port() + "/");
        System.out.println("Press Ctrl+C to stop.");
    }
}
