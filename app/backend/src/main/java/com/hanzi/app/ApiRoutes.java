package com.hanzi.app;

import com.sun.net.httpserver.HttpExchange;
import com.hanzi.app.services.AnkiSyncService;
import com.hanzi.app.services.AuthService;
import com.hanzi.app.services.AuthService.AuthException;
import com.hanzi.app.services.DictionaryService;
import com.hanzi.app.services.FlashcardService;
import com.hanzi.app.services.MnemonicService;
import com.hanzi.app.services.MnemonicService.MnemonicException;
import com.hanzi.app.services.PreferenceService;
import com.hanzi.app.services.PreferenceService.PreferenceException;
import com.hanzi.app.utils.HttpHelper;
import java.io.IOException;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;

public final class ApiRoutes {
    private final DictionaryService dictionary;
    private final FlashcardService flashcards;
    private final MnemonicService mnemonics;
    private final AnkiSyncService ankiSync;
    private final PreferenceService preferences;
    private final AuthService auth;

    public ApiRoutes(
            DictionaryService dictionary,
            FlashcardService flashcards,
            MnemonicService mnemonics,
            AnkiSyncService ankiSync,
            PreferenceService preferences,
            AuthService auth) {
        this.dictionary = dictionary;
        this.flashcards = flashcards;
        this.mnemonics = mnemonics;
        this.ankiSync = ankiSync;
        this.preferences = preferences;
        this.auth = auth;
    }

    public void handle(HttpExchange exchange, String path, String rawPath, Map<String, String> params)
            throws IOException, SQLException {
        String method = exchange.getRequestMethod();
        if ("OPTIONS".equals(method)) {
            HttpHelper.sendNoContent(exchange);
            return;
        }

        if (isGet(method, path, "/api/health")) {
            HttpHelper.sendJson(exchange, 200, healthPayload());
            return;
        }

        if (isGet(method, path, "/api/metadata") || isGet(method, path, "/api/explore/metadata")) {
            HttpHelper.sendJson(exchange, 200, dictionary.metadata());
            return;
        }

        if (isGet(method, path, "/api/search") || isGet(method, path, "/api/explore/search")) {
            int limit = HttpHelper.clamp(HttpHelper.parseInt(params.getOrDefault("limit", "40"), 40), 1, 120);
            HttpHelper.sendJson(exchange, 200, Map.of("results", dictionary.search(
                    params.getOrDefault("q", ""),
                    params.get("hsk"),
                    params.get("stroke_min"),
                    params.get("stroke_max"),
                    limit)));
            return;
        }

        if ("GET".equals(method) && path.startsWith("/api/glyph/")) {
            sendCharacterDetail(exchange, HttpHelper.decodePath(rawPath.substring("/api/glyph/".length())));
            return;
        }

        if ("GET".equals(method) && path.startsWith("/api/characters/")) {
            sendCharacterDetail(exchange, HttpHelper.decodePath(rawPath.substring("/api/characters/".length())));
            return;
        }

        if (path.startsWith("/api/cards")) {
            sendStub(exchange, flashcards.notImplemented(operation(method, path)));
            return;
        }

        if (path.startsWith("/api/mnemonics")) {
            handleMnemonics(exchange, method, path);
            return;
        }

        if (path.startsWith("/api/anki")) {
            sendStub(exchange, ankiSync.notImplemented(operation(method, path)));
            return;
        }

        if (path.startsWith("/api/preferences")) {
            handlePreferences(exchange, method, path, params);
            return;
        }

        if (path.startsWith("/api/auth")) {
            handleAuth(exchange, method, path);
            return;
        }

        HttpHelper.sendJson(exchange, 404, Map.of("error", "Unknown API route"));
    }

    private void sendCharacterDetail(HttpExchange exchange, String key) throws IOException, SQLException {
        Map<String, Object> entry = dictionary.characterDetail(key);
        if (entry == null) {
            HttpHelper.sendJson(exchange, 404, Map.of("error", "Glyph not found"));
            return;
        }
        HttpHelper.sendJson(exchange, 200, entry);
    }

    private void sendStub(HttpExchange exchange, Map<String, Object> payload) throws IOException {
        HttpHelper.sendJson(exchange, 501, payload);
    }

    private void handleAuth(HttpExchange exchange, String method, String path) throws IOException, SQLException {
        try {
            if ("POST".equals(method) && "/api/auth/register".equals(path)) {
                HttpHelper.sendJson(exchange, 201, auth.register(
                        HttpHelper.readJsonObject(exchange),
                        HttpHelper.userAgent(exchange),
                        HttpHelper.clientIp(exchange)));
                return;
            }

            if ("POST".equals(method) && "/api/auth/sign-in".equals(path)) {
                HttpHelper.sendJson(exchange, 200, auth.signIn(
                        HttpHelper.readJsonObject(exchange),
                        HttpHelper.userAgent(exchange),
                        HttpHelper.clientIp(exchange)));
                return;
            }

            if ("POST".equals(method) && "/api/auth/sign-out".equals(path)) {
                HttpHelper.sendJson(exchange, 200, auth.signOut(HttpHelper.bearerToken(exchange)));
                return;
            }

            if ("GET".equals(method) && "/api/auth/session".equals(path)) {
                HttpHelper.sendJson(exchange, 200, auth.session(HttpHelper.bearerToken(exchange)));
                return;
            }

            HttpHelper.sendJson(exchange, 404, Map.of("error", "Unknown auth route"));
        } catch (AuthException ex) {
            HttpHelper.sendJson(exchange, ex.status(), Map.of("error", ex.getMessage()));
        }
    }

    private void handlePreferences(HttpExchange exchange, String method, String path, Map<String, String> params)
            throws IOException, SQLException {
        try {
            AuthService.SessionContext session = auth.requireSession(HttpHelper.bearerToken(exchange));
            if (isGet(method, path, "/api/preferences")) {
                HttpHelper.sendJson(exchange, 200, preferences.overview(session));
                return;
            }

            if (isGet(method, path, "/api/preferences/radicals")) {
                HttpHelper.sendJson(exchange, 200, preferences.componentMeaningsPayload(session, params.get("glyph")));
                return;
            }

            if ("POST".equals(method) && "/api/preferences/radicals".equals(path)) {
                HttpHelper.sendJson(exchange, 201, preferences.saveComponentMeaning(session, HttpHelper.readJsonObject(exchange)));
                return;
            }

            if ("PUT".equals(method) && path.startsWith("/api/preferences/radicals/")) {
                String glyph = HttpHelper.decodePath(path.substring("/api/preferences/radicals/".length()));
                Map<String, Object> request = HttpHelper.readJsonObject(exchange);
                if (request.containsKey("definitions")) {
                    HttpHelper.sendJson(exchange, 200, preferences.replaceComponentMeanings(session, glyph, request));
                } else {
                    HttpHelper.sendJson(exchange, 200, preferences.rankComponentMeanings(session, glyph, request));
                }
                return;
            }

            if ("PATCH".equals(method) && path.startsWith("/api/preferences/radicals/")) {
                PreferencePath preferencePath = preferencePath(path);
                HttpHelper.sendJson(exchange, 200, preferences.updateComponentMeaning(
                        session, preferencePath.glyph(), preferencePath.preferenceId(), HttpHelper.readJsonObject(exchange)));
                return;
            }

            if ("DELETE".equals(method) && path.startsWith("/api/preferences/radicals/")) {
                PreferencePath preferencePath = preferencePath(path);
                HttpHelper.sendJson(exchange, 200, preferences.deleteComponentMeaning(
                        session, preferencePath.glyph(), preferencePath.preferenceId()));
                return;
            }

            sendStub(exchange, preferences.notImplemented(operation(method, path)));
        } catch (AuthException ex) {
            HttpHelper.sendJson(exchange, ex.status(), Map.of("error", ex.getMessage()));
        } catch (PreferenceException ex) {
            HttpHelper.sendJson(exchange, ex.status(), Map.of("error", ex.getMessage()));
        }
    }

    private void handleMnemonics(HttpExchange exchange, String method, String path)
            throws IOException, SQLException {
        try {
            AuthService.SessionContext session = auth.requireSession(HttpHelper.bearerToken(exchange));

            if (isGet(method, path, "/api/mnemonics/templates")) {
                HttpHelper.sendJson(exchange, 200, mnemonics.templates());
                return;
            }

            if ("POST".equals(method) && "/api/mnemonics/generate".equals(path)) {
                HttpHelper.sendJson(exchange, 201, mnemonics.generate(session, HttpHelper.readJsonObject(exchange)));
                return;
            }

            if ("GET".equals(method) && path.startsWith("/api/mnemonics/runs/")) {
                String runId = HttpHelper.decodePath(path.substring("/api/mnemonics/runs/".length()));
                HttpHelper.sendJson(exchange, 200, mnemonics.run(session, runId));
                return;
            }

            if ("PATCH".equals(method) && path.startsWith("/api/mnemonics/runs/")) {
                String runId = HttpHelper.decodePath(path.substring("/api/mnemonics/runs/".length()));
                HttpHelper.sendJson(exchange, 200, mnemonics.updateRun(session, runId, HttpHelper.readJsonObject(exchange)));
                return;
            }

            sendStub(exchange, mnemonics.notImplemented(operation(method, path)));
        } catch (AuthException ex) {
            HttpHelper.sendJson(exchange, ex.status(), Map.of("error", ex.getMessage()));
        } catch (MnemonicException ex) {
            HttpHelper.sendJson(exchange, ex.status(), Map.of("error", ex.getMessage()));
        }
    }

    private Map<String, Object> healthPayload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", true);
        payload.put("app", "hanzi-cardgen");
        payload.put("implemented_services", Map.of(
                "explore", true,
                "character_detail", true,
                "mnemonic_generation", true,
                "auth", auth.isConfigured()));
        payload.put("scaffolded_services", Map.of(
                "flashcard_creation", true,
                "anki_sync", true,
                "preferences", true,
                "auth", !auth.isConfigured()));
        return payload;
    }

    private static boolean isGet(String method, String path, String expectedPath) {
        return "GET".equals(method) && expectedPath.equals(path);
    }

    private static String operation(String method, String path) {
        return method + " " + path;
    }

    private static PreferencePath preferencePath(String path) {
        String suffix = path.substring("/api/preferences/radicals/".length());
        String[] pieces = suffix.split("/", 2);
        String preferenceId = pieces.length > 1 ? HttpHelper.decodePath(pieces[1]) : "";
        return new PreferencePath(HttpHelper.decodePath(pieces[0]), preferenceId);
    }

    private record PreferencePath(String glyph, String preferenceId) {}
}
