-- PostgreSQL app-state schema for the first hosted slice:
-- authentication plus per-user component meanings for mnemonic generation.
--
-- The generated dictionary remains in dictionary/dict.sqlite3. Component
-- preferences are keyed by the actual component glyph because mnemonic
-- generation already knows the character's component glyphs.

CREATE EXTENSION IF NOT EXISTS pgcrypto;
CREATE EXTENSION IF NOT EXISTS citext;

CREATE TABLE IF NOT EXISTS app_metadata (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

INSERT INTO app_metadata (key, value)
VALUES ('schema_version', '1')
ON CONFLICT (key) DO NOTHING;

CREATE TABLE IF NOT EXISTS users (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    email CITEXT UNIQUE,
    username CITEXT UNIQUE,
    display_name TEXT NOT NULL,
    password_hash TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'active'
        CHECK (status IN ('active', 'disabled', 'deleted')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_active_at TIMESTAMPTZ,
    password_updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (email IS NOT NULL OR username IS NOT NULL)
);

CREATE INDEX IF NOT EXISTS idx_users_status
    ON users(status);

CREATE UNIQUE INDEX IF NOT EXISTS idx_users_display_name_unique
    ON users(lower(display_name));

CREATE TABLE IF NOT EXISTS user_sessions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    token_hash TEXT NOT NULL UNIQUE,
    user_agent TEXT,
    ip_address INET,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ NOT NULL,
    absolute_expires_at TIMESTAMPTZ NOT NULL DEFAULT now() + interval '12 hours',
    revoked_at TIMESTAMPTZ
);

ALTER TABLE user_sessions
    ADD COLUMN IF NOT EXISTS absolute_expires_at TIMESTAMPTZ NOT NULL DEFAULT now() + interval '12 hours';

CREATE INDEX IF NOT EXISTS idx_user_sessions_user_active
    ON user_sessions(user_id, expires_at)
    WHERE revoked_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_user_sessions_expires
    ON user_sessions(expires_at)
    WHERE revoked_at IS NULL;

-- One row is one user-approved meaning for one component glyph.
--
-- Main mnemonic generation lookup:
--
--   SELECT component_glyph, meaning, rank, is_primary
--   FROM user_component_meanings
--   WHERE user_id = $1
--     AND component_glyph = ANY($2::text[])
--   ORDER BY rank, component_glyph, meaning;
CREATE TABLE IF NOT EXISTS user_component_meanings (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    component_glyph TEXT NOT NULL CHECK (component_glyph <> ''),
    component_token TEXT,
    meaning TEXT NOT NULL CHECK (meaning <> '' AND char_length(meaning) <= 50),
    rank INTEGER NOT NULL CHECK (rank BETWEEN 0 AND 4),
    is_primary BOOLEAN NOT NULL DEFAULT false,
    use_in_mnemonics BOOLEAN NOT NULL DEFAULT false,
    notes TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (user_id, component_glyph, meaning),
    UNIQUE (user_id, component_glyph, rank)
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_user_component_meanings_one_primary
    ON user_component_meanings(user_id, component_glyph)
    WHERE is_primary;

ALTER TABLE user_component_meanings
    ADD COLUMN IF NOT EXISTS use_in_mnemonics BOOLEAN NOT NULL DEFAULT false;

CREATE INDEX IF NOT EXISTS idx_user_component_meanings_lookup
    ON user_component_meanings(user_id, rank ASC, component_glyph)
    INCLUDE (meaning, is_primary, use_in_mnemonics);

CREATE TABLE IF NOT EXISTS user_standard_definition_preferences (
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    component_glyph TEXT NOT NULL CHECK (component_glyph <> ''),
    use_in_mnemonics BOOLEAN NOT NULL DEFAULT false,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, component_glyph)
);

CREATE INDEX IF NOT EXISTS idx_user_standard_definition_preferences_lookup
    ON user_standard_definition_preferences(user_id, component_glyph)
    WHERE use_in_mnemonics;

CREATE TABLE IF NOT EXISTS mnemonic_generation_runs (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    glyph TEXT NOT NULL CHECK (glyph <> ''),
    target_meaning TEXT,
    structure_template_id TEXT NOT NULL,
    source_type TEXT NOT NULL DEFAULT 'synthetic_llm'
        CHECK (source_type IN ('synthetic_llm', 'sourced')),
    synthetic BOOLEAN NOT NULL DEFAULT true,
    status TEXT NOT NULL DEFAULT 'completed'
        CHECK (status IN ('completed', 'failed')),
    model_name TEXT,
    model_version TEXT,
    prompt TEXT NOT NULL,
    input_snapshot JSONB NOT NULL,
    generated_mnemonic TEXT,
    edited_mnemonic TEXT,
    error_message TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_mnemonic_generation_runs_user_glyph
    ON mnemonic_generation_runs(user_id, glyph, created_at DESC);
