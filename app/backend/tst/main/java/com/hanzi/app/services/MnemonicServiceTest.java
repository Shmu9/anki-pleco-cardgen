package com.hanzi.app.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.hanzi.app.services.AuthService.SessionContext;
import com.hanzi.app.services.MnemonicService.MnemonicException;
import com.hanzi.app.testutils.TestUtils;
import com.hanzi.app.testutils.TestUtils.StaticMethodInvoker;
import com.hanzi.app.testutils.TestUtils.ThrowingRunnable;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

public class MnemonicServiceTest {
    private static final StaticMethodInvoker PRIVATE_METHODS =
            TestUtils.staticMethods(MnemonicService.class, MnemonicServiceTest::parameterTypes);

    @Test
    public void unconfiguredServiceRejectsStatefulOperations() {
        MnemonicService service = new MnemonicService(null, " ", null, null);
        SessionContext session = sessionContext();

        assertMnemonicException(503, "Authentication database is not configured.",
                () -> service.generate(session, Map.of("glyph", "好", "templateId", "scene")));
        assertMnemonicException(503, "Authentication database is not configured.",
                () -> service.run(session, UUID.randomUUID().toString()));
        assertMnemonicException(503, "Authentication database is not configured.",
                () -> service.updateRun(session, UUID.randomUUID().toString(), Map.of("mnemonicText", "edited")));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void templatesExposeCuratedStructureChoices() {
        MnemonicService service = new MnemonicService(null, " ", null, null);

        List<Map<String, Object>> templates = (List<Map<String, Object>>) service.templates().get("templates");

        assertEquals(List.of("scene", "component-ladder", "sound-hook", "compact-cue"),
                templates.stream().map(template -> template.get("id")).toList());
        assertEquals("Scene Story", templates.getFirst().get("name"));
    }

    @Test
    public void normalizeJdbcUrlAcceptsCommonPostgresForms() throws Exception {
        assertEquals("jdbc:postgresql://localhost/hanzi", PRIVATE_METHODS.invokeString("normalizeJdbcUrl", "postgres://localhost/hanzi"));
        assertEquals("jdbc:postgresql://localhost/hanzi", PRIVATE_METHODS.invokeString("normalizeJdbcUrl", "postgresql://localhost/hanzi"));
        assertEquals("jdbc:postgresql://localhost/hanzi", PRIVATE_METHODS.invokeString("normalizeJdbcUrl", "jdbc:postgresql://localhost/hanzi"));
        assertEquals("jdbc:h2:mem:test", PRIVATE_METHODS.invokeString("normalizeJdbcUrl", " jdbc:h2:mem:test "));
        assertNull(PRIVATE_METHODS.invokeString("normalizeJdbcUrl", "   "));
    }

    @Test
    public void requestValidationRejectsMissingGlyphAndUnknownTemplate() {
        assertMnemonicException(400, "Glyph is required.",
                () -> PRIVATE_METHODS.invoke("requireString", Map.of("glyph", " "), "glyph", "Glyph is required."));
        assertMnemonicException(400, "Unknown mnemonic template.",
                () -> PRIVATE_METHODS.invoke("template", "does-not-exist"));
    }

    @Test
    public void runIdValidationRequiresUuid() throws Exception {
        String runId = UUID.randomUUID().toString();

        assertEquals(runId, PRIVATE_METHODS.invokeString("requireRunId", " " + runId + " "));
        assertMnemonicException(400, "Mnemonic run ID is required.",
                () -> PRIVATE_METHODS.invoke("requireRunId", "not-a-uuid"));
    }

    @Test
    public void normalizeMnemonicRemovesLeadingLabelOnly() throws Exception {
        assertEquals("A *woman* (女) becomes **good**.",
                PRIVATE_METHODS.invokeString("normalizeMnemonic", " Mnemonic: A *woman* (女) becomes **good**. "));
        assertEquals("A story without a label.",
                PRIVATE_METHODS.invokeString("normalizeMnemonic", " A story without a label. "));
    }

    private static SessionContext sessionContext() {
        UUID userId = UUID.fromString("8c413b41-b4ca-40ce-ae7d-8f4b704f422f");
        return new SessionContext(userId, Map.of("id", userId.toString()), Map.of("id", UUID.randomUUID().toString()));
    }

    private static void assertMnemonicException(int expectedStatus, String expectedMessage, ThrowingRunnable action) {
        TestUtils.assertStatusException(
                MnemonicException.class, expectedStatus, expectedMessage, MnemonicException::status, action);
    }

    private static Class<?>[] parameterTypes(String name, Object[] args) {
        if ("requireString".equals(name)) {
            return new Class<?>[] { Map.class, String.class, String.class };
        }
        Class<?>[] types = new Class<?>[args.length];
        for (int index = 0; index < args.length; index++) {
            types[index] = String.class;
        }
        return types;
    }
}
