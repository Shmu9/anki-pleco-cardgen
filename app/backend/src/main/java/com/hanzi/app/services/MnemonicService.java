package com.hanzi.app.services;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

public final class MnemonicService extends StubService {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final String DEFAULT_MODEL = "gemma4:e4b";
    private static final String DEFAULT_OLLAMA_URL = "http://localhost:11434";
    private static final int DEFAULT_MAX_NEW_TOKENS = 1000;

    private final DictionaryService dictionary;
    private final String dbUrl;
    private final String dbUser;
    private final String dbPassword;
    private final HttpClient httpClient;
    private final String modelName;
    private final String ollamaUrl;
    private final int maxNewTokens;

    public MnemonicService() {
        this(null, null, null, null);
    }

    public MnemonicService(DictionaryService dictionary, String dbUrl, String dbUser, String dbPassword) {
        this(
                dictionary,
                dbUrl,
                dbUser,
                dbPassword,
                firstEnv("HANZI_MNEMONIC_MODEL", DEFAULT_MODEL),
                firstEnv("HANZI_OLLAMA_URL", DEFAULT_OLLAMA_URL),
                intEnv("HANZI_MNEMONIC_MAX_NEW_TOKENS", DEFAULT_MAX_NEW_TOKENS));
    }

    public MnemonicService(
            DictionaryService dictionary,
            String dbUrl,
            String dbUser,
            String dbPassword,
            String modelName,
            String ollamaUrl,
            int maxNewTokens) {
        super("mnemonic generation", List.of(
                "GET /api/mnemonics/templates",
                "POST /api/mnemonics/generate",
                "GET /api/mnemonics/runs/{runId}",
                "PATCH /api/mnemonics/runs/{runId}"));
        this.dictionary = dictionary;
        this.dbUrl = normalizeJdbcUrl(dbUrl);
        this.dbUser = blankToNull(dbUser);
        this.dbPassword = blankToNull(dbPassword);
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        this.modelName = blankToNull(modelName) == null ? DEFAULT_MODEL : modelName.trim();
        this.ollamaUrl = blankToNull(ollamaUrl) == null ? DEFAULT_OLLAMA_URL : ollamaUrl.trim();
        this.maxNewTokens = maxNewTokens <= 0 ? DEFAULT_MAX_NEW_TOKENS : maxNewTokens;
    }

    public Map<String, Object> templates() {
        return Map.of("templates", TEMPLATES.stream().map(Template::payload).toList());
    }

    public Map<String, Object> generate(AuthService.SessionContext sessionContext, Map<String, Object> request)
            throws SQLException, MnemonicException {
        requireConfigured();
        String glyph = requireString(request, "glyph", "Glyph is required.");
        String templateId = optionalString(request.get("templateId"), "scene");
        Template template = template(templateId);
        PreparedRun prepared = prepareRun(sessionContext, glyph, template);
        return runAndStore(sessionContext, prepared);
    }

    public Map<String, Object> run(AuthService.SessionContext sessionContext, String runId)
            throws SQLException, MnemonicException {
        requireConfigured();
        try (Connection conn = connect()) {
            Map<String, Object> run = findRun(conn, sessionContext.userId(), requireRunId(runId));
            if (run == null) {
                throw new MnemonicException(404, "Mnemonic run not found.");
            }
            return run;
        }
    }

    public Map<String, Object> updateRun(AuthService.SessionContext sessionContext, String runId, Map<String, Object> request)
            throws SQLException, MnemonicException {
        requireConfigured();
        String text = optionalString(firstPresent(request, "mnemonicText", "editedMnemonic"), "");
        if (text.isBlank()) {
            throw new MnemonicException(400, "Mnemonic text is required.");
        }
        try (Connection conn = connect();
                PreparedStatement statement = conn.prepareStatement("""
                        UPDATE mnemonic_generation_runs
                        SET edited_mnemonic = ?,
                            updated_at = now()
                        WHERE user_id = ?
                          AND id = ?::uuid
                        RETURNING *
                        """)) {
            statement.setString(1, text.trim());
            statement.setObject(2, sessionContext.userId());
            statement.setString(3, requireRunId(runId));
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw new MnemonicException(404, "Mnemonic run not found.");
                }
                return runMap(rows);
            }
        }
    }

    private Map<String, Object> runAndStore(AuthService.SessionContext sessionContext, PreparedRun prepared)
            throws SQLException, MnemonicException {
        String generated = null;
        String errorMessage = null;
        String status = "completed";
        try {
            generated = normalizeMnemonic(callOllama(prepared.prompt));
        } catch (RuntimeException ex) {
            status = "failed";
            errorMessage = ex.getMessage();
        }

        try (Connection conn = connect()) {
            return insertRun(conn, sessionContext.userId(), prepared, generated, status, errorMessage);
        }
    }

    @SuppressWarnings("unchecked")
    private PreparedRun prepareRun(AuthService.SessionContext sessionContext, String lookup, Template template)
            throws SQLException, MnemonicException {
        if (dictionary == null) {
            throw new MnemonicException(503, "Dictionary service is not configured.");
        }
        Map<String, Object> payload = dictionary.mnemonicEntry(lookup);
        if (payload == null) {
            throw new MnemonicException(404, "Glyph not found.");
        }
        Map<String, Object> entry = (Map<String, Object>) payload.get("entry");
        List<Map<String, Object>> dictionaryComponents =
                (List<Map<String, Object>>) payload.getOrDefault("base_components_with_definition", List.of());
        String glyph = stringValue(entry.get("glyph"));
        if (glyph == null) {
            glyph = lookup.trim();
        }
        String targetMeaning = stringValue(entry.get("k_definition"));
        List<ComponentInput> components = componentInputs(sessionContext, dictionaryComponents);
        Map<String, Object> snapshot = snapshot(glyph, targetMeaning, template, components);
        String prompt = buildPrompt(glyph, targetMeaning, template, components);
        return new PreparedRun(glyph, targetMeaning, template.id(), prompt, snapshot);
    }

    private List<ComponentInput> componentInputs(AuthService.SessionContext sessionContext, List<Map<String, Object>> dictionaryComponents)
            throws SQLException, MnemonicException {
        Set<String> glyphs = new LinkedHashSet<>();
        for (Map<String, Object> component : dictionaryComponents) {
            String glyph = componentGlyph(component);
            if (glyph != null) {
                glyphs.add(glyph);
            }
        }
        Map<String, List<UserMeaning>> userMeanings = userMnemonicMeanings(sessionContext.userId(), glyphs);
        Set<String> standardPreferences = standardDefinitionPreferences(sessionContext.userId(), glyphs);

        List<ComponentInput> inputs = new ArrayList<>();
        for (Map<String, Object> component : dictionaryComponents) {
            String glyph = componentGlyph(component);
            if (glyph == null) {
                continue;
            }
            String token = stringValue(component.get("token"));
            String standardDefinition = stringValue(component.get("definition"));
            List<UserMeaning> selectedMeanings = userMeanings.getOrDefault(glyph, List.of());
            boolean useStandard = selectedMeanings.isEmpty() || standardPreferences.contains(glyph);
            List<MeaningInput> meanings = new ArrayList<>();
            for (UserMeaning selectedMeaning : selectedMeanings) {
                meanings.add(new MeaningInput(selectedMeaning.meaning(), "user_component_meanings", selectedMeaning.id()));
            }
            if (useStandard && standardDefinition != null && !standardDefinition.isBlank()) {
                meanings.add(new MeaningInput(standardDefinition, "dictionary.sqlite", null));
            }
            if (meanings.isEmpty()) {
                meanings.add(new MeaningInput("meaning unavailable", "dictionary.sqlite", null));
            }
            inputs.add(new ComponentInput(
                    glyph,
                    token,
                    intValue(component.get("position")),
                    intValue(component.get("depth")),
                    meanings,
                    useStandard,
                    !selectedMeanings.isEmpty()));
        }
        return inputs;
    }

    private Map<String, List<UserMeaning>> userMnemonicMeanings(UUID userId, Set<String> glyphs)
            throws SQLException, MnemonicException {
        requireConfigured();
        if (glyphs.isEmpty()) {
            return Map.of();
        }
        String placeholders = placeholders(glyphs.size());
        try (Connection conn = connect();
                PreparedStatement statement = conn.prepareStatement("""
                        SELECT id, component_glyph, meaning
                        FROM user_component_meanings
                        WHERE user_id = ?
                          AND use_in_mnemonics
                          AND component_glyph IN (%s)
                        ORDER BY component_glyph, rank, meaning
                        """.formatted(placeholders))) {
            int index = 1;
            statement.setObject(index++, userId);
            for (String glyph : glyphs) {
                statement.setString(index++, glyph);
            }
            try (ResultSet rows = statement.executeQuery()) {
                Map<String, List<UserMeaning>> meanings = new LinkedHashMap<>();
                while (rows.next()) {
                    meanings.computeIfAbsent(rows.getString("component_glyph"), ignored -> new ArrayList<>())
                            .add(new UserMeaning(rows.getString("id"), rows.getString("meaning")));
                }
                return meanings;
            }
        }
    }

    private Set<String> standardDefinitionPreferences(UUID userId, Set<String> glyphs)
            throws SQLException, MnemonicException {
        requireConfigured();
        if (glyphs.isEmpty()) {
            return Set.of();
        }
        String placeholders = placeholders(glyphs.size());
        try (Connection conn = connect();
                PreparedStatement statement = conn.prepareStatement("""
                        SELECT component_glyph
                        FROM user_standard_definition_preferences
                        WHERE user_id = ?
                          AND use_in_mnemonics
                          AND component_glyph IN (%s)
                        """.formatted(placeholders))) {
            int index = 1;
            statement.setObject(index++, userId);
            for (String glyph : glyphs) {
                statement.setString(index++, glyph);
            }
            try (ResultSet rows = statement.executeQuery()) {
                Set<String> preferences = new LinkedHashSet<>();
                while (rows.next()) {
                    preferences.add(rows.getString("component_glyph"));
                }
                return preferences;
            }
        }
    }

    private String buildPrompt(String glyph, String targetMeaning, Template template, List<ComponentInput> components) {
        String constituentText = components.isEmpty()
                ? "- No constituent data found in dict.sqlite3."
                : components.stream()
                        .map(component -> "- %s (%s): %s".formatted(
                                component.glyph(),
                                component.token() == null ? component.glyph() : component.token(),
                                component.meaningText()))
                        .toList()
                        .stream()
                        .reduce((left, right) -> left + "\n" + right)
                        .orElse("- No constituent data found in dict.sqlite3.");

        return """
                Create a simple, vivid mnemonic to remember the Chinese character "%s".
                Target character meaning: %s
                Use only these constituent meanings as the building blocks:
                %s

                Mnemonic structure: %s
                %s

                Think briefly to create a mnemonic sentence that is grammatically correct. Do not invent extra radicals or components.
                Radical/component meanings should be in italics, and the target character meaning should be in bold.
                Ensure the radicals/components themselves are included in brackets () without italics.

                Example 1:
                钞 / 鈔 (money) has constituents 钅 (metal; gold; money) and 少 (few; little).
                Mnemonic: A small piece of *metal* (钅) is shaved into a *few* (少) tiny valuable bits, becoming **money**.

                Example 2:
                乖 (disobedient; rebellious) has constituents 千 (thousand) and 北 (north).
                Mnemonic: A *thousand* (千) people decided to **disobey/rebel** against the government and fight back against *North* (北) Korea.

                Mnemonic for "%s":
                """.formatted(
                        glyph,
                        targetMeaning == null || targetMeaning.isBlank() ? "meaning unavailable" : targetMeaning,
                        constituentText,
                        template.name(),
                        template.promptInstruction(),
                        glyph);
    }

    private String callOllama(String prompt) {
        String endpoint = ollamaUrl.replaceAll("/+$", "") + "/api/generate";
        try {
            Map<String, Object> payload = mapOf(
                    "model", modelName,
                    "prompt", prompt,
                    "stream", false,
                    "think", false,
                    "options", Map.of(
                            "temperature", 0.7,
                            "num_predict", maxNewTokens));
            HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(120))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(payload)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            Map<String, Object> body = MAPPER.readValue(response.body(), MAP_TYPE);
            if (response.statusCode() >= 400 || body.containsKey("error")) {
                throw new RuntimeException("Ollama error: " + Objects.toString(body.get("error"), response.body()));
            }
            return Objects.toString(body.get("response"), "").trim();
        } catch (IOException | InterruptedException | IllegalArgumentException ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new RuntimeException(
                    "Could not reach Ollama at " + ollamaUrl + ". Is Ollama running, and is the model pulled with `ollama pull " + modelName + "`?",
                    ex);
        }
    }

    private Map<String, Object> insertRun(
            Connection conn,
            UUID userId,
            PreparedRun prepared,
            String generated,
            String status,
            String errorMessage)
            throws SQLException, MnemonicException {
        try (PreparedStatement statement = conn.prepareStatement("""
                INSERT INTO mnemonic_generation_runs (
                    user_id, glyph, target_meaning, structure_template_id, source_type, synthetic, status,
                    model_name, model_version, prompt, input_snapshot, generated_mnemonic, error_message
                )
                VALUES (?, ?, ?, ?, 'synthetic_llm', true, ?, ?, ?, ?, ?::jsonb, ?, ?)
                RETURNING *
                """)) {
            statement.setObject(1, userId);
            statement.setString(2, prepared.glyph);
            statement.setString(3, prepared.targetMeaning);
            statement.setString(4, prepared.templateId);
            statement.setString(5, status);
            statement.setString(6, modelName);
            statement.setString(7, modelName);
            statement.setString(8, prepared.prompt);
            statement.setString(9, json(prepared.snapshot));
            statement.setString(10, generated);
            statement.setString(11, errorMessage);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return runMap(rows);
            }
        }
    }

    private Map<String, Object> findRun(Connection conn, UUID userId, String runId) throws SQLException, MnemonicException {
        try (PreparedStatement statement = conn.prepareStatement("""
                SELECT *
                FROM mnemonic_generation_runs
                WHERE user_id = ?
                  AND id = ?::uuid
                LIMIT 1
                """)) {
            statement.setObject(1, userId);
            statement.setString(2, runId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? runMap(rows) : null;
            }
        }
    }

    private Map<String, Object> runMap(ResultSet rows) throws SQLException, MnemonicException {
        Map<String, Object> run = new LinkedHashMap<>();
        String edited = rows.getString("edited_mnemonic");
        String generated = rows.getString("generated_mnemonic");
        run.put("id", rows.getString("id"));
        run.put("glyph", rows.getString("glyph"));
        run.put("targetMeaning", rows.getString("target_meaning"));
        run.put("structureTemplateId", rows.getString("structure_template_id"));
        run.put("sourceType", rows.getString("source_type"));
        run.put("synthetic", rows.getBoolean("synthetic"));
        run.put("status", rows.getString("status"));
        run.put("modelName", rows.getString("model_name"));
        run.put("modelVersion", rows.getString("model_version"));
        run.put("prompt", rows.getString("prompt"));
        run.put("inputSnapshot", readJsonMap(rows.getString("input_snapshot")));
        run.put("generatedMnemonic", generated);
        run.put("editedMnemonic", edited);
        run.put("mnemonicText", edited == null || edited.isBlank() ? generated : edited);
        run.put("errorMessage", rows.getString("error_message"));
        run.put("createdAt", objectString(rows, "created_at"));
        run.put("updatedAt", objectString(rows, "updated_at"));
        return run;
    }

    private Map<String, Object> snapshot(String glyph, String targetMeaning, Template template, List<ComponentInput> components) {
        return mapOf(
                "glyph", glyph,
                "targetMeaning", targetMeaning,
                "structureTemplate", template.payload(),
                "components", components.stream().map(ComponentInput::payload).toList(),
                "sourceContentAvailable", false,
                "generatedAt", Instant.now().toString());
    }

    private Connection connect() throws SQLException {
        loadPostgresDriver();
        if (dbUser == null) {
            return DriverManager.getConnection(dbUrl);
        }
        Properties props = new Properties();
        props.setProperty("user", dbUser);
        if (dbPassword != null) {
            props.setProperty("password", dbPassword);
        }
        return DriverManager.getConnection(dbUrl, props);
    }

    private void requireConfigured() throws MnemonicException {
        if (dbUrl == null) {
            throw new MnemonicException(503, "Authentication database is not configured.");
        }
    }

    private static void loadPostgresDriver() throws SQLException {
        try {
            Class.forName("org.postgresql.Driver");
        } catch (ClassNotFoundException ex) {
            throw new SQLException("PostgreSQL JDBC driver is not available.", ex);
        }
    }

    private static String normalizeMnemonic(String value) {
        String mnemonic = value == null ? "" : value.trim();
        if (mnemonic.regionMatches(true, 0, "Mnemonic:", 0, "Mnemonic:".length())) {
            mnemonic = mnemonic.substring("Mnemonic:".length()).trim();
        }
        return mnemonic;
    }

    private static String componentGlyph(Map<String, Object> component) {
        String glyph = stringValue(component.get("glyph"));
        return glyph == null ? stringValue(component.get("token")) : glyph;
    }

    private static Template template(String id) throws MnemonicException {
        return TEMPLATES.stream()
                .filter(template -> template.id().equals(id))
                .findFirst()
                .orElseThrow(() -> new MnemonicException(400, "Unknown mnemonic template."));
    }

    private static String placeholders(int count) {
        return String.join(", ", java.util.Collections.nCopies(count, "?"));
    }

    private static String json(Map<String, Object> value) throws MnemonicException {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new MnemonicException(500, "Could not serialize mnemonic snapshot.");
        }
    }

    private static Map<String, Object> readJsonMap(String value) throws MnemonicException {
        if (value == null || value.isBlank()) {
            return Map.of();
        }
        try {
            return MAPPER.readValue(value, MAP_TYPE);
        } catch (JsonProcessingException ex) {
            throw new MnemonicException(500, "Could not read mnemonic snapshot.");
        }
    }

    private static Object firstPresent(Map<String, Object> request, String first, String second) {
        return request.containsKey(first) ? request.get(first) : request.get(second);
    }

    private static String requireString(Map<String, Object> request, String key, String message) throws MnemonicException {
        String value = optionalString(request.get(key), "");
        if (value.isBlank()) {
            throw new MnemonicException(400, message);
        }
        return value;
    }

    private static String requireRunId(String id) throws MnemonicException {
        String value = optionalString(id, "");
        try {
            UUID.fromString(value);
            return value;
        } catch (IllegalArgumentException ex) {
            throw new MnemonicException(400, "Mnemonic run ID is required.");
        }
    }

    private static String optionalString(Object value, String fallback) {
        return value == null ? fallback : value.toString().trim();
    }

    private static String stringValue(Object value) {
        String string = value == null ? null : value.toString().trim();
        return string == null || string.isBlank() ? null : string;
    }

    private static int intValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value == null || value.toString().isBlank()) {
            return 0;
        }
        try {
            return Integer.parseInt(value.toString());
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static String objectString(ResultSet rows, String column) throws SQLException {
        Object value = rows.getObject(column);
        return value == null ? null : value.toString();
    }

    private static String normalizeJdbcUrl(String value) {
        String normalized = blankToNull(value);
        if (normalized == null || normalized.startsWith("jdbc:")) {
            return normalized;
        }
        if (normalized.startsWith("postgres://")) {
            return "jdbc:postgresql://" + normalized.substring("postgres://".length());
        }
        if (normalized.startsWith("postgresql://")) {
            return "jdbc:postgresql://" + normalized.substring("postgresql://".length());
        }
        return normalized;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String firstEnv(String key, String fallback) {
        String value = blankToNull(System.getenv(key));
        return value == null ? fallback : value;
    }

    private static int intEnv(String key, int fallback) {
        String value = blankToNull(System.getenv(key));
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static Map<String, Object> mapOf(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], pairs[i + 1]);
        }
        return map;
    }

    private static final List<Template> TEMPLATES = List.of(
            new Template(
                    "scene",
                    "Scene Story",
                    "Build one vivid scene where the component meanings interact and naturally lead to the target meaning."),
            new Template(
                    "component-ladder",
                    "Component Ladder",
                    "Move component by component in order, linking each image into a short story that ends on the target meaning."),
            new Template(
                    "sound-hook",
                    "Sound Hook",
                    "Use a pronunciation or sound-like hook only if it fits naturally, while still grounding the mnemonic in the listed components."),
            new Template(
                    "compact-cue",
                    "Compact Cue",
                    "Write a low-word-count cue suitable for fast flashcard review, with no extra explanation."));

    private record Template(String id, String name, String promptInstruction) {
        Map<String, Object> payload() {
            return mapOf("id", id, "name", name, "promptInstruction", promptInstruction);
        }
    }

    private record UserMeaning(String id, String meaning) {}

    private record MeaningInput(String meaning, String source, String preferenceId) {
        Map<String, Object> payload() {
            return mapOf("meaning", meaning, "source", source, "preferenceId", preferenceId);
        }
    }

    private record ComponentInput(
            String glyph,
            String token,
            int position,
            int depth,
            List<MeaningInput> meanings,
            boolean usedStandardDefinition,
            boolean usedUserMeanings) {
        String meaningText() {
            return meanings.stream().map(MeaningInput::meaning).reduce((left, right) -> left + "; " + right).orElse("meaning unavailable");
        }

        Map<String, Object> payload() {
            return mapOf(
                    "glyph", glyph,
                    "token", token,
                    "position", position,
                    "depth", depth,
                    "meanings", meanings.stream().map(MeaningInput::payload).toList(),
                    "usedStandardDefinition", usedStandardDefinition,
                    "usedUserMeanings", usedUserMeanings);
        }
    }

    private static final class PreparedRun {
        final String glyph;
        final String targetMeaning;
        final String templateId;
        final String prompt;
        final Map<String, Object> snapshot;

        PreparedRun(String glyph, String targetMeaning, String templateId, String prompt, Map<String, Object> snapshot) {
            this.glyph = glyph;
            this.targetMeaning = targetMeaning;
            this.templateId = templateId;
            this.prompt = prompt;
            this.snapshot = snapshot;
        }
    }

    public static final class MnemonicException extends Exception {
        private final int status;

        public MnemonicException(int status, String message) {
            super(Objects.requireNonNull(message));
            this.status = status;
        }

        public int status() {
            return status;
        }
    }
}
